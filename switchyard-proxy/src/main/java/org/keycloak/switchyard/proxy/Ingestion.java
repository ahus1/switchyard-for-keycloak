// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.IngestResponse;
import org.keycloak.switchyard.common.SwitchyardBatch;

/** Accepts validated batches from either cluster in every cutover mode and delivers them synchronously when possible (R-ING-1, R-ING-5, R-DLV-8). */
@ApplicationScoped
public class Ingestion {

    private final SwitchyardEventStore store;
    private final ReadinessMonitor readiness;
    private final Deliverer deliverer;
    private final Vertx vertx;
    private final SwitchyardConfig config;
    private final Object claimLock;
    private final Map<Long, ClusterName> synchronous = new ConcurrentHashMap<>();

    @Inject
    public Ingestion(SwitchyardEventStore store, ReadinessMonitor readiness, Deliverer deliverer, Vertx vertx,
            SwitchyardConfig config) {
        this.store = store;
        this.readiness = readiness;
        this.deliverer = deliverer;
        this.vertx = vertx;
        this.config = config;
        this.claimLock = deliverer.claimLock();
    }

    /**
     * The {@code seqId}s of batches under synchronous delivery (R-DLV-8): from the moment the batch is stored until its delivery attempt ends,
     * including an attempt that outlived the forward timeout.
     * The cutover backlog check (R-PRX-12) excludes them.
     * A batch whose attempt failed is no longer in the set, as it is then queued like any other.
     */
    public Set<Long> synchronousSeqIds() {
        synchronized (claimLock) {
            return Set.copyOf(synchronous.keySet());
        }
    }

    /**
     * The batches queued for {@code target} that count as backlog (R-PRX-12): every pending batch and every in-flight batch not under synchronous delivery.
     * A pending batch always counts, also one whose synchronous attempt failed and is not yet out of the set.
     */
    long backlog(ClusterName target) {
        synchronized (claimLock) {
            Set<Long> inFlight = new HashSet<>(store.inFlightSeqIds(target));
            inFlight.removeAll(synchronous.keySet());
            return store.pendingSeqIds(target).size() + inFlight.size();
        }
    }

    /**
     * Stores the batch for the peer of its source cluster, which assigns its {@code seqId} (R-ING-2, A-8),
     * and tries to deliver it before the forward timeout.
     * The future completes with the outcome known at that time and never fails for delivery reasons.
     */
    public Future<IngestResponse> ingest(SwitchyardBatch batch) {
        ClusterName target = batch.sourceCluster().peer();
        long seqId;
        Optional<QueuedBatch> claimed = Optional.empty();
        synchronized (claimLock) {
            seqId = store.store(batch);
            synchronous.put(seqId, target);
            if (readiness.isReady(target) && deliverer.acquireSlots(target, 1) == 1) {
                claimed = store.claim(target, seqId);
                if (claimed.isEmpty()) {
                    deliverer.releaseSlots(target, 1);
                }
            }
            if (claimed.isEmpty()) {
                synchronous.remove(seqId);
            }
        }
        if (claimed.isEmpty()) {
            return Future.succeededFuture(new IngestResponse(seqId, DeliveryOutcome.QUEUED));
        }
        Promise<IngestResponse> promise = Promise.promise();
        long timer = vertx.setTimer(Math.max(1, config.forwardTimeout().toMillis()),
                id -> promise.tryComplete(new IngestResponse(seqId, DeliveryOutcome.QUEUED)));
        deliverer.send(target, claimed.get()).onSuccess(outcome -> {
            synchronous.remove(seqId);
            vertx.cancelTimer(timer);
            promise.tryComplete(new IngestResponse(seqId, outcome));
        });
        return promise.future();
    }
}
