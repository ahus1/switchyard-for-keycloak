// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.store;

import java.util.Objects;
import java.util.Optional;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DecisionAnswer.Outcome;
import org.keycloak.switchyard.common.RoutingDecision;
import org.switchyardforkeycloak.spi.store.SwitchyardDecisionFenceEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardEpochGuardEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardStateEntity;

/**
 * Reads and conditionally commits the cluster's routing and capture decision in {@code SWITCHYARD_STATE} (R-CAP-1, R-CAP-27, R-CAP-30, R-PRX-157).
 * A decision never sets the clone-ready marker; only the marker barrier on the active source does, through {@link CloneBarrier} (R-CAP-26).
 * Every method runs in the caller's transaction.
 */
public final class StateStore {

    private StateStore() {
    }

    /** Where the controller sends a decision. */
    public enum Site {
        /** The cluster the decision commits on: the serving cluster for wake and sleep, the target for a drain, the return cluster for a cancel. */
        COMMIT,
        /** The other recording cluster, best-effort after the commit; it never adopts an epoch from the copy (R-CAP-27). */
        COPY
    }

    /** The outcome and the state stored afterwards. */
    public record Result(Outcome outcome, CaptureRecord state) {
    }

    /** Reads the stored state from the database rather than the persistence context; empty without a committed generation. */
    public static Optional<CaptureRecord> read(EntityManager em) {
        SwitchyardStateEntity entity = em.find(SwitchyardStateEntity.class, SwitchyardStateEntity.SINGLETON);
        if (entity == null) {
            return Optional.empty();
        }
        em.refresh(entity);
        return Optional.of(toRecord(entity));
    }

    /**
     * Raises the fenced generation to at least {@code generation}, so that no commit or copy at or below it is stored any more, and reads the
     * stored state under the same lock as a commit; the controller resolves an uncertain commit from this read (R-PRX-163).
     */
    public static Optional<CaptureRecord> fence(EntityManager em, long generation) {
        if (generation < 1) {
            throw new IllegalArgumentException("A fence needs a positive generation");
        }
        SwitchyardDecisionFenceEntity fence = lockFence(em);
        if (generation > fence.getGeneration()) {
            fence.setGeneration(generation);
            em.flush();
        }
        return read(em);
    }

    /**
     * Commits the decision under the row's lock unless a higher generation is stored, or the same generation with other content.
     * At its commit site a recording decision adopts its epoch only from sleeping and only on its destination, the cluster that commits the
     * wake; within the running epoch it keeps the active source and marker. A copy stores the generation, destination, route and drain, but
     * keeps the local capture mode, epoch, active source and marker unless it carries the local epoch. Sleep clears the epoch, the active source
     * and clone readiness, and keeps the destination with the new generation; it ends a running epoch only when it names it as the ended epoch,
     * so a delayed sleep for an earlier cycle is stale (R-CAP-28, R-CAP-32). A generation at or below the fenced one is stale (R-PRX-163). A commit that starts or ends an epoch locks every epoch guard stripe
     * in order, so no apply that checked the old epoch under its stripe is still running.
     *
     * @throws IllegalArgumentException for a decision that is not well formed
     */
    public static Result commit(EntityManager em, RoutingDecision decision, Site site, ClusterName self, long now) {
        validate(decision);
        // the fence's lock comes first, so a fence and a commit are ordered even before the cluster stores a decision
        long fenced = lockFence(em).getGeneration();
        SwitchyardStateEntity entity = em.find(SwitchyardStateEntity.class, SwitchyardStateEntity.SINGLETON, LockModeType.PESSIMISTIC_WRITE);
        if (entity != null) {
            em.refresh(entity, LockModeType.PESSIMISTIC_WRITE);
            if (decision.generation() < entity.getGeneration()) {
                return new Result(Outcome.STALE, toRecord(entity));
            }
        }
        if (decision.generation() <= fenced) {
            return new Result(Outcome.STALE, entity == null ? null : toRecord(entity));
        }
        Fields stored = entity == null ? null : Fields.of(entity);
        if (decision.captureState() == CaptureState.SLEEPING && stored != null && stored.epoch() != null && decision.endedEpoch() != null
                && !decision.endedEpoch().equals(stored.epoch())) {
            return new Result(Outcome.STALE, toRecord(entity));
        }
        Fields next = next(stored, decision, site, self);
        if (next == null) {
            return new Result(Outcome.CONFLICT, toRecord(entity));
        }
        if (stored != null && decision.generation() == entity.getGeneration()) {
            return new Result(stored.equals(next) ? Outcome.IDENTICAL : Outcome.CONFLICT, toRecord(entity));
        }
        if (!Objects.equals(stored == null ? null : stored.epoch(), next.epoch())) {
            lockEpochGuards(em);
        }
        if (entity == null) {
            entity = new SwitchyardStateEntity();
            entity.setId(SwitchyardStateEntity.SINGLETON);
            next.applyTo(entity, now);
            em.persist(entity);
        } else {
            next.applyTo(entity, now);
        }
        em.flush();
        return new Result(Outcome.COMMITTED, toRecord(entity));
    }

    // null when the decision conflicts with the stored epoch
    private static Fields next(Fields stored, RoutingDecision decision, Site site, ClusterName self) {
        String drainFrom = decision.drainFrom() == null ? null : decision.drainFrom().name();
        if (decision.captureState() == CaptureState.SLEEPING) {
            if (stored != null && stored.epoch() != null && decision.endedEpoch() == null) {
                return null;
            }
            return new Fields(decision.generation(), decision.destination(), CaptureState.SLEEPING, decision.route(), null, null, null, null, null, null,
                    null, null, null, null);
        }
        String storedEpoch = stored == null ? null : stored.epoch();
        boolean sameEpoch = decision.recordingEpoch().equals(storedEpoch);
        if (site == Site.COPY && !sameEpoch) {
            return stored == null
                    ? new Fields(decision.generation(), decision.destination(), CaptureState.SLEEPING, decision.route(), null, null, null, null, null,
                            null, null, decision.drainPhase(), drainFrom, decision.drainDeadline())
                    : stored.decided(decision, drainFrom);
        }
        if (sameEpoch) {
            return stored.decided(decision, drainFrom);
        }
        if (storedEpoch != null || decision.destination() != self) {
            return null;
        }
        return new Fields(decision.generation(), decision.destination(), CaptureState.RECORDING, decision.route(), self, decision.recordingEpoch(), null,
                null, null, null, null, decision.drainPhase(), drainFrom, decision.drainDeadline());
    }

    private static void validate(RoutingDecision decision) {
        if (decision == null || decision.generation() < 1 || decision.destination() == null || decision.captureState() == null || decision.route() == null) {
            throw new IllegalArgumentException("A decision needs a positive generation, a destination, a capture state and a route");
        }
        boolean recording = decision.captureState() == CaptureState.RECORDING;
        if (recording == (decision.recordingEpoch() == null)) {
            throw new IllegalArgumentException("A recording decision needs an epoch, and a sleeping one has none");
        }
        boolean drain = decision.drainPhase() != null;
        if (drain != (decision.drainFrom() != null) || drain != (decision.drainDeadline() != null)) {
            throw new IllegalArgumentException("A drain needs its phase, the cluster being drained and a deadline together");
        }
        if (drain && !recording) {
            throw new IllegalArgumentException("A drain needs recording");
        }
        if (recording && decision.endedEpoch() != null) {
            throw new IllegalArgumentException("Only a sleeping decision ends an epoch");
        }
    }

    private static SwitchyardDecisionFenceEntity lockFence(EntityManager em) {
        SwitchyardDecisionFenceEntity fence = em.find(SwitchyardDecisionFenceEntity.class, SwitchyardDecisionFenceEntity.SINGLETON,
                LockModeType.PESSIMISTIC_WRITE);
        if (fence == null) {
            throw new IllegalStateException("The changelog inserts the decision fence; it is missing");
        }
        em.refresh(fence, LockModeType.PESSIMISTIC_WRITE);
        return fence;
    }

    // in stripe order, the same order as every other taker of more than one stripe
    private static void lockEpochGuards(EntityManager em) {
        em.createQuery("SELECT g FROM SwitchyardEpochGuardEntity g ORDER BY g.stripe", SwitchyardEpochGuardEntity.class)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                .getResultList();
    }

    static CaptureRecord toRecord(SwitchyardStateEntity entity) {
        return new CaptureRecord(entity.getCaptureMode(), entity.getDecidedAt(), entity.getRoute(), entity.getGeneration(), entity.getDestination(),
                entity.getEpoch(), entity.getCloneMarker(), entity.getCloneVerified(), entity.getActiveSource(), entity.getDrainPhase(),
                entity.getDrainDirection() == null ? null : ClusterName.valueOf(entity.getDrainDirection()), entity.getDrainDeadline());
    }

    private record Fields(long generation, ClusterName destination, CaptureState mode, CaptureRoute route, ClusterName activeSource, String epoch,
            String cloneMarker, Long cloneMarkedAt, Boolean cloneVerified, String barrierSample, Long barrierAt, String drainPhase, String drainFrom,
            Long drainDeadline) {

        static Fields of(SwitchyardStateEntity entity) {
            return new Fields(entity.getGeneration(), entity.getDestination(), entity.getCaptureMode(), entity.getRoute(), entity.getActiveSource(),
                    entity.getEpoch(), entity.getCloneMarker(), entity.getCloneMarkedAt(), entity.getCloneVerified(), entity.getCloneBarrierSample(),
                    entity.getCloneBarrierAt(), entity.getDrainPhase(), entity.getDrainDirection(), entity.getDrainDeadline());
        }

        // the decision's routing with this state's capture mode, cycle and clone readiness
        Fields decided(RoutingDecision decision, String drainFrom) {
            return new Fields(decision.generation(), decision.destination(), mode, decision.route(), activeSource, epoch, cloneMarker, cloneMarkedAt,
                    cloneVerified, barrierSample, barrierAt, decision.drainPhase(), drainFrom, decision.drainDeadline());
        }

        void applyTo(SwitchyardStateEntity entity, long now) {
            entity.setGeneration(generation);
            entity.setDestination(destination);
            entity.setCaptureMode(mode);
            entity.setRoute(route);
            entity.setDecidedAt(now);
            entity.setActiveSource(activeSource);
            entity.setEpoch(epoch);
            entity.setCloneMarker(cloneMarker);
            entity.setCloneMarkedAt(cloneMarkedAt);
            entity.setCloneVerified(cloneVerified);
            entity.setCloneBarrierSample(barrierSample);
            entity.setCloneBarrierAt(barrierAt);
            entity.setDrainPhase(drainPhase);
            entity.setDrainDirection(drainFrom);
            entity.setDrainDeadline(drainDeadline);
        }
    }
}
