// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import java.time.Clock;
import java.time.Duration;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.proxy.common.QueuedBatch;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;

/**
 * The meters of the queue, the delivery and the spill, registered at start with fixed tag values; the gauges read the
 * state the queue keeps already (R-MET-10 … R-MET-12, R-MET-23, D-218, D-293).
 */
@ApplicationScoped
public class QueueMetrics {

    static final String QUEUE_BATCHES = "switchyard.queue.batches";
    static final String QUEUE_BYTES = "switchyard.queue.bytes";
    static final String QUEUE_OLDEST_AGE = "switchyard.queue.oldest.age";
    static final String QUEUE_LIMIT = "switchyard.queue.limit";
    static final String QUEUE_ACCEPTING = "switchyard.queue.accepting";
    static final String QUEUE_RECEIVED = "switchyard.queue.received";
    static final String DELIVERY_ATTEMPTS = "switchyard.delivery.attempts";
    static final String DELIVERY_SLOT = "switchyard.delivery.slot";
    static final String DELIVERY_CONCURRENCY = "switchyard.delivery.concurrency";
    static final String REPLICATION_LAG = "switchyard.replication.lag";
    /** Around the default forward timeout, 200 ms; not configurable (R-MET-11). */
    private static final Duration[] LAG_BUCKETS = {Duration.ofMillis(25), Duration.ofMillis(50), Duration.ofMillis(100), Duration.ofMillis(200),
        Duration.ofMillis(500), Duration.ofMillis(1000)};
    static final String QUEUE_MEMORY = "switchyard.queue.memory";
    static final String QUEUE_MEMORY_LIMIT = "switchyard.queue.memory.limit";
    static final String SPILL_DISK = "switchyard.spill.disk";
    static final String SPILL_UNREAD = "switchyard.spill.unread";
    static final String SPILL_WRITE = "switchyard.spill.write";
    static final String SPILL_FAULT = "switchyard.spill.fault";

    private final Map<ClusterName, Timer> spillWrites = new EnumMap<>(ClusterName.class);
    private final Map<ClusterName, Map<Boolean, Timer>> lags = new EnumMap<>(ClusterName.class);
    private final Clock clock;
    private final Map<ClusterName, Counter> accepted = new EnumMap<>(ClusterName.class);
    private final Map<ClusterName, Counter> rejected = new EnumMap<>(ClusterName.class);
    private final Map<ClusterName, Counter> slotSeconds = new EnumMap<>(ClusterName.class);
    private final Map<ClusterName, Map<DeliveryOutcome, Counter>> attempts = new EnumMap<>(ClusterName.class);

    @Inject
    public QueueMetrics(MeterRegistry registry, SwitchyardEventStore store, SwitchyardConfig config, Clock clock) {
        this.clock = clock;
        registerQueues(registry, store, config, clock);
        registerSpill(registry, store, config);
    }

    /** Counts a batch the queue accepted or refused because it was full. */
    public void received(ClusterName target, boolean accepted) {
        (accepted ? this.accepted : rejected).get(target).increment();
    }

    /** The batches the queue accepted since the controller started, for the rates of the status (R-STA-52). */
    public long acceptedTotal(ClusterName target) {
        return (long) accepted.get(target).count();
    }

    /** The batches the controller delivered since it started, for the rates of the status (R-STA-52). */
    public long deliveredTotal(ClusterName target) {
        return (long) attempts.get(target).get(DeliveryOutcome.APPLIED).count();
    }

    /** Counts a delivery attempt: {@code APPLIED} as delivered, {@code QUEUED} as retried and {@code FAILED} as failed. */
    public void attempt(ClusterName target, DeliveryOutcome outcome) {
        attempts.get(target).get(outcome).increment();
    }

    /** Records the replication lag of a batch applied at the target, when it found no batch waiting at its acceptance (R-MET-11, D-217). */
    public void replicated(ClusterName target, QueuedBatch queued) {
        if (queued.fresh()) {
            Duration lag = Duration.between(queued.acceptedAt(), clock.instant());
            lags.get(target).get(queued.draining()).record(lag.isNegative() ? Duration.ZERO : lag);
        }
    }

    /** Adds the time a delivery held its slot. */
    public void slotUsed(ClusterName target, long nanos) {
        slotSeconds.get(target).increment(nanos / 1e9);
    }

    private void registerQueues(MeterRegistry registry, SwitchyardEventStore store, SwitchyardConfig config, Clock clock) {
        for (ClusterName target : ClusterName.values()) {
            String tag = target.name();
            Gauge.builder(QUEUE_BATCHES, () -> {
                TargetStats stats = store.stats(target);
                return stats.pending() + stats.inFlight();
            }).tag("target", tag).description("The batches in the queue, waiting or in delivery").register(registry);
            Gauge.builder(QUEUE_BYTES, () -> store.stats(target).openBytes()).tag("target", tag).baseUnit("bytes")
                    .description("The JSON size of the queued batches, as the queue counts it against its limit").register(registry);
            Gauge.builder(QUEUE_OLDEST_AGE, () -> store.stats(target).oldestPendingAcceptedAt()
                    .map(at -> Duration.between(at, clock.instant()).toMillis() / 1000.0).orElse(0.0))
                    .tag("target", tag).baseUnit("seconds").description("The age of the oldest queued batch, 0 when the queue is empty")
                    .register(registry);
            Gauge.builder(QUEUE_LIMIT, () -> config.queue().maxSize().asLongValue()).tag("target", tag).baseUnit("bytes")
                    .description("The queue's limit, switchyard.queue.max-size").register(registry);
            Gauge.builder(QUEUE_ACCEPTING, () -> store.accepting(target) ? 1 : 0).tag("target", tag)
                    .description("1 while the queue accepts batches, 0 while it refuses them until its bytes fall below three quarters of its limit").register(registry);
            accepted.put(target, receivedCounter(registry, tag, "accepted"));
            rejected.put(target, receivedCounter(registry, tag, "rejected"));
            Map<DeliveryOutcome, Counter> perOutcome = new EnumMap<>(DeliveryOutcome.class);
            perOutcome.put(DeliveryOutcome.APPLIED, attemptCounter(registry, tag, "delivered"));
            perOutcome.put(DeliveryOutcome.QUEUED, attemptCounter(registry, tag, "retried"));
            perOutcome.put(DeliveryOutcome.FAILED, attemptCounter(registry, tag, "failed"));
            attempts.put(target, perOutcome);
            Map<Boolean, Timer> perDraining = new HashMap<>();
            for (boolean draining : new boolean[] {true, false}) {
                perDraining.put(draining, Timer.builder(REPLICATION_LAG).tag("target", tag).tag("draining", String.valueOf(draining))
                        .serviceLevelObjectives(LAG_BUCKETS)
                        .description("The time from accepting a batch that found no batch waiting to its apply at the target").register(registry));
            }
            lags.put(target, perDraining);
            slotSeconds.put(target, Counter.builder(DELIVERY_SLOT).tag("target", tag).baseUnit("seconds")
                    .description("The seconds that delivery slots were in use, summed over all slots").register(registry));
            Gauge.builder(DELIVERY_CONCURRENCY, () -> config.delivery().concurrency()).tag("target", tag)
                    .description("The configured number of concurrent deliveries").register(registry);
        }
    }

    private void registerSpill(MeterRegistry registry, SwitchyardEventStore store, SwitchyardConfig config) {
        for (ClusterName cluster : ClusterName.values()) {
            String tag = cluster.name();
            Gauge.builder(QUEUE_MEMORY, () -> store.stats(cluster).memoryBytes()).tag("target", tag).baseUnit("bytes")
                    .description("The JSON size of the batches in memory, which counts against switchyard.queue.memory-size").register(registry);
            Gauge.builder(QUEUE_MEMORY_LIMIT, () -> config.queue().memorySize().asLongValue()).tag("target", tag).baseUnit("bytes")
                    .description("The limit of the memory, switchyard.queue.memory-size").register(registry);
            Gauge.builder(SPILL_DISK, () -> store.stats(cluster).diskBytes()).tag("target", tag).baseUnit("bytes")
                    .description("The bytes the target's spill segments take on disk").register(registry);
            Gauge.builder(SPILL_UNREAD, () -> store.stats(cluster).unreadBytes()).tag("target", tag).baseUnit("bytes")
                    .description("The bytes in the target's spill not yet read back").register(registry);
            spillWrites.put(cluster, Timer.builder(SPILL_WRITE).tag("target", tag)
                    .description("The time each write of a batch to the target's spill took").register(registry));
            Gauge.builder(SPILL_FAULT, () -> store.stats(cluster).spillFault() == null ? 0 : 1).tag("target", tag)
                    .description("1 while the target's spill has a record that could not be read, which stops its delivery until the controller restarts").register(registry);
        }
        store.onSpillWrite((target, nanos) -> spillWrites.get(target).record(nanos, TimeUnit.NANOSECONDS));
    }

    private static Counter receivedCounter(MeterRegistry registry, String target, String outcome) {
        return Counter.builder(QUEUE_RECEIVED).tag("target", target).tag("outcome", outcome)
                .description("Batches the queue received, by outcome").register(registry);
    }

    private static Counter attemptCounter(MeterRegistry registry, String target, String outcome) {
        return Counter.builder(DELIVERY_ATTEMPTS).tag("target", target).tag("outcome", outcome)
                .description("Delivery attempts, by outcome; a batch given up counts as failed").register(registry);
    }
}
