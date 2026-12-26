// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.store;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.TypedQuery;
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
 * order (R-SPI-93), reading the blocking groups before their members (D-377). Taking a cut and an administrative removal both lock the stored state's row, so a removal either precedes the cut or
 * invalidates it; the check reads the cut's state after its blockers, so a member that a removal hid shows as an invalidated cut.
 */
public final class SourceCut {

    // a parked group is neither applied nor accepted by a queue, so it blocks too (R-PRX-156, R-SPI-122)
    private static final List<DispatchState> BLOCKING = List.of(DispatchState.PENDING, DispatchState.RESERVED, DispatchState.IN_FLIGHT,
            DispatchState.DEAD_LETTER, DispatchState.PARKED);

    private SourceCut() {
    }

    /** What one cleanup pass removed; a pass that used its whole limit leaves more for the next one. */
    public record Pass(int members, int cuts, boolean more) {
    }

    /** Takes cut {@code cutId} without a limit on its members. */
    public static CutTaken take(EntityManager em, ClusterName source, String epoch, String cutId, long now) {
        return take(em, source, epoch, cutId, now, null);
    }

    /**
     * Takes cut {@code cutId} if the source records {@code epoch} and holds at most {@code maxBacklog} outstanding obligations of it;
     * otherwise answers without a cut, with the state it holds and, for a backlog, its count (R-PRX-162, D-377). An exact count runs
     * before the state's lock, so a large backlog is refused before the slower take; one that grew past the limit meanwhile removes the cut
     * it took in the same transaction.
     */
    public static CutTaken take(EntityManager em, ClusterName source, String epoch, String cutId, long now, Long maxBacklog) {
        if (maxBacklog != null) {
            long backlog = em.createQuery("SELECT COUNT(b) FROM SwitchyardObligationEntity b WHERE b.sourceCluster = :source AND b.epoch = :epoch",
                    Long.class)
                    .setParameter("source", source)
                    .setParameter("epoch", epoch)
                    .getSingleResult();
            if (backlog > maxBacklog) {
                SwitchyardStateEntity state = em.find(SwitchyardStateEntity.class, SwitchyardStateEntity.SINGLETON);
                return new CutTaken(null, backlog, state == null ? null : StateStore.toRecord(state), CutTaken.Refusal.BACKLOG);
            }
        }
        return takeCounted(em, source, epoch, cutId, now, maxBacklog);
    }

    /** The take after the count: a backlog that grew past the limit meanwhile removes the cut it took. */
    static CutTaken takeCounted(EntityManager em, ClusterName source, String epoch, String cutId, long now, Long maxBacklog) {
        SwitchyardStateEntity state = lockState(em);
        if (state == null || state.getCaptureMode() != CaptureState.RECORDING || epoch == null || !epoch.equals(state.getEpoch())) {
            return new CutTaken(null, null, state == null ? null : StateStore.toRecord(state), CutTaken.Refusal.EPOCH);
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
        if (maxBacklog != null && members > maxBacklog) {
            em.createQuery("DELETE FROM SwitchyardCutMemberEntity m WHERE m.cutId = :cut").setParameter("cut", cutId).executeUpdate();
            em.createQuery("DELETE FROM SwitchyardCutEntity c WHERE c.cutId = :cut").setParameter("cut", cutId).executeUpdate();
            return new CutTaken(null, (long) members, StateStore.toRecord(state), CutTaken.Refusal.BACKLOG);
        }
        return new CutTaken(cutId, (long) members, StateStore.toRecord(state), null);
    }

    /**
     * The blockers of the cut in up to {@code limit} groups after group ID {@code after}: members whose obligation still exists and whose group
     * is not accepted by queue {@code incarnation}, or without an incarnation not accepted by any queue, as for the cluster that is not serving.
     * Dead letters, parked groups, other queues and attempts in flight all block; the controller may match an
     * attempt in flight against its own admissions, never anything else. It reads the source's blocking groups of the epoch first, through
     * their index, and only then their members, so a check without a blocker never reads the cut's members (D-377); a blocking group that
     * holds no member, as a later commit wrote it, still counts against the limit, and a page may carry no blocker yet continue.
     */
    public static CutPage page(EntityManager em, String cutId, String incarnation, String after, int limit) {
        SwitchyardCutEntity taken = em.find(SwitchyardCutEntity.class, cutId);
        if (taken == null) {
            return new CutPage(false, List.of(), null);
        }
        TypedQuery<Object[]> query = em.createQuery("SELECT d.groupId, d.state, d.attemptId, d.incarnation, d.reason FROM SwitchyardDispatchEntity d"
                + " WHERE d.sourceCluster = :source AND d.epoch = :epoch AND d.groupId > :after"
                + " AND (d.state IN :blocking OR d.state = :queued"
                + (incarnation == null ? ")" : " AND (d.incarnation IS NULL OR d.incarnation <> :incarnation))")
                + " ORDER BY d.groupId", Object[].class)
                .setParameter("source", taken.getSourceCluster())
                .setParameter("epoch", taken.getEpoch())
                .setParameter("after", after == null ? "" : after)
                .setParameter("blocking", BLOCKING)
                .setParameter("queued", DispatchState.QUEUED)
                .setMaxResults(limit + 1);
        if (incarnation != null) {
            query.setParameter("incarnation", incarnation);
        }
        List<Object[]> groups = query.getResultList();
        List<Object[]> read = groups.subList(0, Math.min(limit, groups.size()));
        Map<String, Object[]> byGroup = new HashMap<>();
        read.forEach(row -> byGroup.put((String) row[0], row));
        List<CutPage.Blocker> blockers = new ArrayList<>();
        if (!byGroup.isEmpty()) {
            List<Object[]> members = em.createQuery("SELECT m.obligationId, b.groupId, b.realmId FROM SwitchyardObligationEntity b,"
                    + " SwitchyardCutMemberEntity m WHERE b.groupId IN :groups AND m.cutId = :cut AND m.obligationId = b.obligationId"
                    + " ORDER BY b.groupId, m.obligationId", Object[].class)
                    .setParameter("groups", byGroup.keySet())
                    .setParameter("cut", cutId)
                    .getResultList();
            for (Object[] member : members) {
                Object[] group = byGroup.get((String) member[1]);
                DispatchState state = (DispatchState) group[1];
                blockers.add(new CutPage.Blocker((String) member[0], (String) member[1], (String) member[2], CutPage.State.valueOf(state.name()),
                        (String) group[2], state == DispatchState.QUEUED ? (String) group[3] : null, (String) group[4]));
            }
        }
        // after the blockers: a removal deletes and invalidates in one transaction, so a member it hid shows here as a closed cut
        em.refresh(taken);
        if (taken.getState() != CutState.OPEN) {
            return new CutPage(false, List.of(), null);
        }
        return new CutPage(true, blockers, groups.size() > limit ? (String) read.get(read.size() - 1)[0] : null);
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
