// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import java.util.List;
import java.util.function.Predicate;

import io.vertx.core.Vertx;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.QueuedBatch;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;

/**
 * Delivers queued batches of both targets (R-DLV-2, R-DLV-6, R-DLV-7).
 * It runs on a periodic timer and on wake-ups after a finished attempt, a retry backoff and a cluster turning ready.
 * Each target is handled independently, so a blocked target never holds back the other.
 */
@ApplicationScoped
public class DeliveryWorker {

    private final Vertx vertx;
    private final SwitchyardConfig config;
    private final SwitchyardEventStore store;
    private final ReadinessMonitor readiness;
    private final Deliverer deliverer;
    private final Predicate<ClusterName> deliverable;
    private volatile long timerId = -1;

    @Inject
    public DeliveryWorker(Vertx vertx, SwitchyardConfig config, SwitchyardEventStore store, ReadinessMonitor readiness,
            Deliverer deliverer, Deliverable deliverable) {
        this(vertx, config, store, readiness, deliverer, (Predicate<ClusterName>) deliverable);
    }

    /** @param deliverable whether the worker may deliver to a target, such as an {@code EpochGate} that also requires the target's epoch (R-ING-6) */
    public DeliveryWorker(Vertx vertx, SwitchyardConfig config, SwitchyardEventStore store, ReadinessMonitor readiness,
            Deliverer deliverer, Predicate<ClusterName> deliverable) {
        this.vertx = vertx;
        this.config = config;
        this.store = store;
        this.readiness = readiness;
        this.deliverer = deliverer;
        this.deliverable = deliverable;
    }

    @PostConstruct
    public void start() {
        readiness.onReady(this::wake);
        store.onReadBack(this::wake);
        deliverer.onFinished(this::wake);
        timerId = vertx.setPeriodic(Math.max(1, config.delivery().pollInterval().toMillis()), id -> {
            for (ClusterName target : ClusterName.values()) {
                wake(target);
            }
        });
    }

    @PreDestroy
    public void close() {
        vertx.cancelTimer(timerId);
    }

    /** Asks for a delivery pass of the target; it runs asynchronously and never blocks the caller. */
    public void wake(ClusterName target) {
        vertx.runOnContext(v -> pump(target));
    }

    private void pump(ClusterName target) {
        boolean ready = deliverable.test(target);
        deliverer.expire(target, ready);
        if (!ready) {
            return;
        }
        List<QueuedBatch> claimed = List.of();
        synchronized (deliverer.claimLock()) {
            int slots = deliverer.acquireSlots(target, config.delivery().concurrency());
            if (slots == 0) {
                return;
            }
            try {
                claimed = store.claimNext(target, slots);
            } finally {
                deliverer.releaseSlots(target, slots - claimed.size());
            }
        }
        claimed.forEach(batch -> deliverer.send(target, batch));
    }
}
