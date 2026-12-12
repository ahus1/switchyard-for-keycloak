// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.keycloak.switchyard.common.ClusterName;

/**
 * The proxy's local admission of public requests (feature 027, R-PRX-14, R-PRX-139, plan "Cutover, hold and rollback").
 * One lock covers the publication of the applied {@link ProxySnapshot}, the read of that snapshot together with the choice of a target and the
 * increment of its in-flight count, and the sample of the applied version together with the counts that a poll reports.
 * So a request is never routed under one snapshot and counted after another was acknowledged, and a reported zero covers every request routed under
 * the version reported with it.
 * A request counts until it is released, once, however it ended; a disconnect is no proof that the work it started in Keycloak ended (plan).
 * The monotonic clock is the one that stamps the countdown of a received snapshot.
 */
public class LocalAdmission {

    /**
     * The applied version, what that snapshot enforces and the in-flight count per target, read together; the version and the state are {@code null} while nothing is acknowledged.
     */
    public record Reading(Long appliedVersion, AppliedState applied, Map<String, Long> inFlight) {
        public Reading {
            inFlight = Map.copyOf(inFlight);
        }

        public Reading(Long appliedVersion, Map<String, Long> inFlight) {
            this(appliedVersion, null, inFlight);
        }
    }

    /** Chooses the target of a request from the snapshot it is routed under; {@code closing} tells that the drain's time has passed, by the controller or the local countdown. */
    @FunctionalInterface
    public interface Router {
        ClusterName route(ProxySnapshot snapshot, boolean closing);
    }

    /** A public request counted as in flight to a target until it is released, with the state it was routed under. */
    public static final class Admission<S> {
        private final LocalAdmission owner;
        private final ClusterName cluster;
        private final S state;
        private final AtomicBoolean released = new AtomicBoolean();

        private Admission(LocalAdmission owner, ClusterName cluster, S state) {
            this.owner = owner;
            this.cluster = cluster;
            this.state = state;
        }

        public ClusterName cluster() {
            return cluster;
        }

        /** The state that the request was routed under. */
        public S state() {
            return state;
        }

        /** Stops counting the request; later calls do nothing. */
        public void release() {
            if (released.compareAndSet(false, true)) {
                owner.decrement(cluster);
            }
        }
    }

    private final Object lock = new Object();
    private final LongSupplier nanoTime;
    private final Map<ClusterName, Long> counts = new EnumMap<>(ClusterName.class);
    private ProxySnapshot snapshot;

    public LocalAdmission(LongSupplier nanoTime) {
        this.nanoTime = Objects.requireNonNull(nanoTime);
    }

    public long nanoTime() {
        return nanoTime.getAsLong();
    }

    /** The applied snapshot, or {@code null} until the first configuration was applied. */
    public ProxySnapshot snapshot() {
        synchronized (lock) {
            return snapshot;
        }
    }

    /**
     * Replaces the snapshot as a whole and runs {@code afterPublish}, which resets warning throttles for new rules, with the previous and the new one,
     * all under the lock: no request is admitted or sampled, and no reader sees the new snapshot, before the hook finished.
     * The hook sees the new snapshot through {@link #snapshot()}, as the lock is reentrant.
     * When the hook fails the previous snapshot is restored, so readiness and the reported version stay as they were, and the failure propagates.
     */
    public void publish(ProxySnapshot next, BiConsumer<ProxySnapshot, ProxySnapshot> afterPublish) {
        Objects.requireNonNull(next);
        synchronized (lock) {
            ProxySnapshot previous = snapshot;
            snapshot = next;
            try {
                afterPublish.accept(previous, next);
            } catch (RuntimeException | Error e) {
                snapshot = previous;
                throw e;
            }
        }
    }

    /** Reads the applied version and every target's count in one step; {@code nothingApplied} reports no version, as after a controller restart. */
    public Reading sample(boolean nothingApplied) {
        synchronized (lock) {
            ProxySnapshot applied = snapshot;
            Map<String, Long> read = new LinkedHashMap<>();
            for (ClusterName cluster : ClusterName.values()) {
                read.put(cluster.name(), counts.getOrDefault(cluster, 0L));
            }
            boolean none = nothingApplied || applied == null;
            return new Reading(none ? null : applied.version(),
                    none ? null : new AppliedState(applied.mode(), applied.frozen(), applied.rulesHash(), applied.rules()), read);
        }
    }

    /**
     * Routes a request under the applied snapshot and counts it as in flight to the chosen target in one step.
     * The closing step starts when the snapshot says so or its local countdown ended, so it holds when the controller is unreachable (R-PRX-138).
     *
     * @throws IllegalStateException when no snapshot was applied yet, which a ready proxy never has
     */
    public Admission<ProxySnapshot> admit(Router router) {
        return admit(() -> {
            ProxySnapshot applied = snapshot;
            if (applied == null) {
                throw new IllegalStateException("no configuration applied yet");
            }
            return applied;
        }, applied -> router.route(applied, applied.closingAt(nanoTime.getAsLong())));
    }

    /**
     * Reads a state, chooses a target from it and counts the request, all under the lock of the snapshot, for a state that another source keeps.
     * Nothing is counted when the read or the choice fails.
     */
    public <S> Admission<S> admit(Supplier<S> read, Function<S, ClusterName> choose) {
        synchronized (lock) {
            S state = read.get();
            ClusterName cluster = Objects.requireNonNull(choose.apply(state), "no target chosen");
            counts.merge(cluster, 1L, Long::sum);
            return new Admission<>(this, cluster, state);
        }
    }

    public long inFlight(ClusterName cluster) {
        synchronized (lock) {
            return counts.getOrDefault(cluster, 0L);
        }
    }

    private void decrement(ClusterName cluster) {
        synchronized (lock) {
            counts.merge(cluster, -1L, Long::sum);
        }
    }
}
