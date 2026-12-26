// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.LockTimeoutException;
import jakarta.persistence.PersistenceException;
import jakarta.persistence.PessimisticLockException;
import org.hibernate.exception.ConstraintViolationException;
import org.keycloak.switchyard.common.ApplyAnswer;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.WireHeaders;
import org.keycloak.switchyard.common.WireValidation;
import org.keycloak.switchyard.spi.capture.Guard;
import org.keycloak.switchyard.spi.store.StateStore;
import org.switchyardforkeycloak.spi.store.Buckets;
import org.switchyardforkeycloak.spi.store.SwitchyardEpochGuardEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardReceiptEntity;

/**
 * Admits a protected batch only in the local active epoch with its clone-ready marker, and records a receipt for each obligation in the apply's
 * transaction, so a repeated delivery applies nothing twice (R-APL-1, R-APL-36, R-APL-38).
 * Each apply locks the epoch guard stripes of its groups, which a wake or sleep locks all of before it changes the epoch, so no apply that
 * checked the old epoch is still running when a new one starts.
 */
final class ReceiptGate {

    static final ReceiptGate INSTANCE = new ReceiptGate();

    private ReceiptGate() {
    }

    /** The local cycle does not accept the batch: it sleeps, records another epoch or has no clone-ready marker; the sender may retry. */
    static final class NotActive extends RuntimeException {
        NotActive(String message) {
            super(message, null, false, false);
        }
    }

    /** The violations of the request before anything opens or applies, empty for a valid one. */
    public List<String> violations(SwitchyardBatch batch, ClusterName self, Long applyBy) {
        List<String> violations = new ArrayList<>(WireValidation.strict(batch));
        if (batch.sourceCluster() == null) {
            violations.add("missing sourceCluster");
        } else if (batch.sourceCluster() == self) {
            violations.add("the batch comes from this cluster, " + self);
        }
        if (applyBy == null) {
            violations.add("missing header " + WireHeaders.APPLY_BY);
        }
        return violations;
    }

    /**
     * What admitting a batch found: the positions of the items whose effects to skip, and the lists stored with the receipts of the copies among
     * them, which the answer repeats (R-APL-42).
     */
    record Admitted(Set<Integer> skip, List<ApplyAnswer.Listing> stored) {
    }

    /**
     * Admits the batch in the apply's transaction, after the guard's row locks and before any effect.
     *
     * @throws NotActive when the local cycle does not accept the batch
     */
    public Admitted admit(EntityManager em, String realmId, SwitchyardBatch batch) {
        return admit(em, realmId, batch, applying -> {
        });
    }

    /** What runs after the receipts are read and before any is written, with the positions whose effects apply; it refuses by throwing. */
    @FunctionalInterface
    interface Check {
        void before(Set<Integer> applying);
    }

    /**
     * Admits the batch as {@link #admit(EntityManager, String, SwitchyardBatch)}, running {@code check} on the items that have no receipt yet,
     * so a refusal stores no receipt and a copy of an applied item is never refused (R-APL-40).
     */
    public Admitted admit(EntityManager em, String realmId, SwitchyardBatch batch, Check check) {
        lockStripes(em, stripes(batch));
        String refusal = refusal(StateStore.read(em).orElse(null), batch.recordingEpoch());
        if (refusal != null) {
            throw new NotActive(refusal);
        }
        List<SwitchyardItem> items = batch.items() == null ? List.of() : batch.items();
        Set<Integer> skip = new HashSet<>();
        SortedSet<String> obligations = new TreeSet<>();
        for (int i = 0; i < items.size(); i++) {
            if (!obligations.add(items.get(i).obligationId())) {
                skip.add(i);
            }
        }
        if (obligations.isEmpty()) {
            check.before(new TreeSet<>());
            return new Admitted(skip, List.of());
        }
        Set<String> receipted = new HashSet<>(em.createQuery("SELECT r.obligationId FROM SwitchyardReceiptEntity r WHERE r.epoch = :epoch"
                        + " AND r.sourceCluster = :source AND r.realmId = :realm AND r.obligationId IN :ids", String.class)
                .setParameter("epoch", batch.recordingEpoch())
                .setParameter("source", batch.sourceCluster())
                .setParameter("realm", realmId)
                .setParameter("ids", obligations)
                .getResultList());
        for (int i = 0; i < items.size(); i++) {
            if (receipted.contains(items.get(i).obligationId())) {
                skip.add(i);
            }
        }
        Set<Integer> applying = new TreeSet<>();
        for (int i = 0; i < items.size(); i++) {
            if (!skip.contains(i)) {
                applying.add(i);
            }
        }
        check.before(applying);
        for (String obligation : obligations) {
            if (!receipted.contains(obligation)) {
                SwitchyardReceiptEntity receipt = new SwitchyardReceiptEntity();
                receipt.setEpoch(batch.recordingEpoch());
                receipt.setSourceCluster(batch.sourceCluster());
                receipt.setRealmId(realmId);
                receipt.setObligationId(obligation);
                em.persist(receipt);
            }
        }
        try {
            em.flush();
        } catch (PersistenceException e) {
            // another node inserted the same receipt and committed; the next attempt finds it and skips its effects
            if (causedBy(e, ConstraintViolationException.class)) {
                throw new Guard.LockFailed(e);
            }
            throw e;
        }
        return new Admitted(skip, Settling.stored(em, batch, realmId, receipted));
    }

    /** Why the local state does not accept a batch of the epoch, or {@code null} when it does. */
    static String refusal(CaptureRecord state, String epoch) {
        if (state == null || state.state() != CaptureState.RECORDING || state.recordingEpoch() == null) {
            return "this cluster is not recording";
        }
        if (!state.recordingEpoch().equals(epoch)) {
            return "this cluster records epoch " + state.recordingEpoch() + ", not " + epoch;
        }
        if (state.cloneMarker() == null) {
            return "this cluster has no clone-ready marker for epoch " + epoch;
        }
        return null;
    }

    /** The stripes of the batch's groups in order; a batch without groups, such as a resync, takes the stripe of its attempt. */
    static SortedSet<Short> stripes(SwitchyardBatch batch) {
        SortedSet<Short> stripes = new TreeSet<>();
        if (batch.items() != null) {
            batch.items().stream().map(SwitchyardItem::groupId).filter(Objects::nonNull).forEach(group -> stripes.add(Buckets.of(group.toString())));
        }
        if (stripes.isEmpty()) {
            stripes.add(Buckets.of(batch.attemptId().toString()));
        }
        return stripes;
    }

    // without waiting, as the guard locks rows, so a wake or sleep that holds every stripe makes the guard retry (D-265)
    private static void lockStripes(EntityManager em, SortedSet<Short> stripes) {
        List<SwitchyardEpochGuardEntity> locked;
        try {
            locked = em.createQuery("SELECT g FROM SwitchyardEpochGuardEntity g WHERE g.stripe IN :stripes ORDER BY g.stripe",
                            SwitchyardEpochGuardEntity.class)
                    .setParameter("stripes", stripes)
                    .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                    .setHint("jakarta.persistence.lock.timeout", 0)
                    .getResultList();
        } catch (LockTimeoutException | PessimisticLockException e) {
            throw new Guard.LockFailed(e);
        }
        if (locked.size() != stripes.size()) {
            throw new IllegalStateException("the epoch guard has " + locked.size() + " of the stripes " + stripes);
        }
    }

    private static boolean causedBy(Throwable e, Class<? extends Throwable> type) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)) {
                return true;
            }
        }
        return false;
    }
}
