// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.store;

import java.util.ArrayList;
import java.util.List;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CutPage;
import org.keycloak.switchyard.common.CutTaken;
import org.switchyardforkeycloak.spi.store.CutState;
import org.switchyardforkeycloak.spi.store.DispatchState;
import org.switchyardforkeycloak.spi.store.SwitchyardCutEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardStateEntity;

/**
 * Fixed source cuts for a switch (D-359, R-PRX-156, R-PRX-159): one statement copies the IDs of the source's outstanding obligations of the
 * epoch into {@code SWITCHYARD_CUT_MEMBER}, so its visibility point defines the cut, without clocks, allocated IDs or waiting for an empty
 * outbox; later commits never join it. A check joins the members to the obligations that still exist and pages the blockers in obligation ID
 * order (R-SPI-93). Taking a cut and an administrative removal both lock the stored state's row, so a removal either precedes the cut or
 * invalidates it; the check reads the cut's state after its blockers, so a member that a removal hid shows as an invalidated cut.
 * Staged until T-430 and T-432 call it from the switch and schedule the cleanup.
 */
public final class SourceCut {

    private SourceCut() {
    }

    /** What one cleanup pass removed; a pass that used its whole limit leaves more for the next one. */
    public record Pass(int members, int cuts, boolean more) {
    }

    /** Takes cut {@code cutId} if the source records {@code epoch}; otherwise answers without a cut and with the state it holds. */
    public static CutTaken take(EntityManager em, ClusterName source, String epoch, String cutId, long now) {
        SwitchyardStateEntity state = lockState(em);
        if (state == null || state.getCaptureMode() != CaptureState.RECORDING || epoch == null || !epoch.equals(state.getEpoch())) {
            return new CutTaken(null, null, state == null ? null : StateStore.toRecord(state));
        }
        SwitchyardCutEntity cut = new SwitchyardCutEntity();
        cut.setCutId(cutId);
        cut.setSourceCluster(source);
        cut.setEpoch(epoch);
        cut.setState(CutState.OPEN);
        cut.setCreatedAt(now);
        em.persist(cut);
        em.flush();
        int members = em.createQuery("INSERT INTO SwitchyardCutMemberEntity (cutId, obligationId) SELECT c.cutId, b.obligationId"
                + " FROM SwitchyardCutEntity c, SwitchyardObligationEntity b WHERE c.cutId = :cut AND b.sourceCluster = :source AND b.epoch = :epoch")
                .setParameter("cut", cutId)
                .setParameter("source", source)
                .setParameter("epoch", epoch)
                .executeUpdate();
        return new CutTaken(cutId, (long) members, StateStore.toRecord(state));
    }

    /**
     * The blockers of the cut after obligation ID {@code after}, at most {@code limit}: members whose obligation still exists and whose group is
     * not accepted by queue {@code incarnation}. Dead letters, other queues and attempts in flight all block; the controller may match an
     * attempt in flight against its own admissions, never anything else.
     */
    public static CutPage page(EntityManager em, String cutId, String incarnation, String after, int limit) {
        List<Object[]> rows = em.createQuery("SELECT m.obligationId, b.groupId, b.realmId, d.state, d.attemptId, d.incarnation, d.reason"
                + " FROM SwitchyardCutMemberEntity m, SwitchyardObligationEntity b, SwitchyardDispatchEntity d WHERE m.cutId = :cut"
                + " AND m.obligationId > :after AND b.obligationId = m.obligationId AND d.groupId = b.groupId"
                + " AND (d.state <> :queued OR d.incarnation IS NULL OR d.incarnation <> :incarnation) ORDER BY m.obligationId", Object[].class)
                .setParameter("cut", cutId)
                .setParameter("after", after == null ? "" : after)
                .setParameter("queued", DispatchState.QUEUED)
                .setParameter("incarnation", incarnation == null ? "" : incarnation)
                .setMaxResults(limit + 1)
                .getResultList();
        List<CutPage.Blocker> blockers = new ArrayList<>();
        for (Object[] row : rows.subList(0, Math.min(limit, rows.size()))) {
            DispatchState state = (DispatchState) row[3];
            blockers.add(new CutPage.Blocker((String) row[0], (String) row[1], (String) row[2], CutPage.State.valueOf(state.name()), (String) row[4],
                    state == DispatchState.QUEUED ? (String) row[5] : null, (String) row[6]));
        }
        // after the blockers: a removal deletes and invalidates in one transaction, so a member it hid shows here as a closed cut
        SwitchyardCutEntity cut = em.find(SwitchyardCutEntity.class, cutId);
        if (cut != null) {
            em.refresh(cut);
        }
        if (cut == null || cut.getState() != CutState.OPEN) {
            return new CutPage(false, List.of(), null);
        }
        return new CutPage(true, blockers, rows.size() > limit ? blockers.get(blockers.size() - 1).obligationId() : null);
    }

    /** Marks the open cut completed once its switch decision committed; false if it is no longer open. */
    public static boolean complete(EntityManager em, String cutId) {
        return transition(em, cutId, CutState.COMPLETED);
    }

    /** Invalidates the open cut, for an abandoned switch or a replaced queue; abandonment is not success. False if it is no longer open. */
    public static boolean invalidate(EntityManager em, String cutId) {
        return transition(em, cutId, CutState.INVALIDATED);
    }

    /** Invalidates every open cut of the source; the caller holds the state's row lock and removes obligations in the same transaction. */
    static int invalidateOpen(EntityManager em, ClusterName source) {
        return em.createQuery("UPDATE SwitchyardCutEntity c SET c.state = :invalidated WHERE c.sourceCluster = :source AND c.state = :open")
                .setParameter("invalidated", CutState.INVALIDATED)
                .setParameter("source", source)
                .setParameter("open", CutState.OPEN)
                .executeUpdate();
    }

    /** Locks the stored state's row, which serializes taking a cut with an administrative removal; null without a stored state. */
    static SwitchyardStateEntity lockState(EntityManager em) {
        SwitchyardStateEntity state = em.find(SwitchyardStateEntity.class, SwitchyardStateEntity.SINGLETON, LockModeType.PESSIMISTIC_WRITE);
        if (state != null) {
            em.refresh(state, LockModeType.PESSIMISTIC_WRITE);
        }
        return state;
    }

    /**
     * Removes up to {@code limit} members of cuts that are completed, invalidated or open since before {@code expiredBefore}, oldest first, and
     * each cut once its members are gone; an expired open cut is abandoned, and a check of it answers as closed.
     */
    public static Pass clean(EntityManager em, long expiredBefore, int limit) {
        List<String> cuts = em.createQuery("SELECT c.cutId FROM SwitchyardCutEntity c WHERE c.state <> :open OR c.createdAt < :expired"
                + " ORDER BY c.createdAt, c.cutId", String.class)
                .setParameter("open", CutState.OPEN)
                .setParameter("expired", expiredBefore)
                .setMaxResults(limit)
                .getResultList();
        int members = 0;
        int removed = 0;
        for (String cutId : cuts) {
            int remaining = limit - members;
            List<String> ids = em.createQuery("SELECT m.obligationId FROM SwitchyardCutMemberEntity m WHERE m.cutId = :cut ORDER BY m.obligationId",
                    String.class)
                    .setParameter("cut", cutId)
                    .setMaxResults(remaining)
                    .getResultList();
            if (!ids.isEmpty()) {
                members += em.createQuery("DELETE FROM SwitchyardCutMemberEntity m WHERE m.cutId = :cut AND m.obligationId IN :ids")
                        .setParameter("cut", cutId)
                        .setParameter("ids", ids)
                        .executeUpdate();
            }
            if (ids.size() == remaining) {
                break;
            }
            em.createQuery("DELETE FROM SwitchyardCutEntity c WHERE c.cutId = :cut").setParameter("cut", cutId).executeUpdate();
            removed++;
        }
        em.flush();
        return new Pass(members, removed, members == limit || removed == limit);
    }

    private static boolean transition(EntityManager em, String cutId, CutState to) {
        return em.createQuery("UPDATE SwitchyardCutEntity c SET c.state = :to WHERE c.cutId = :cut AND c.state = :open")
                .setParameter("to", to)
                .setParameter("cut", cutId)
                .setParameter("open", CutState.OPEN)
                .executeUpdate() == 1;
    }
}
