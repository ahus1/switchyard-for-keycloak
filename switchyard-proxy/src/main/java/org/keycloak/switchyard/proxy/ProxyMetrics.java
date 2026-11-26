// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.quarkus.runtime.Startup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;

/**
 * The proxy's meters, all registered at start with fixed tag values; the gauges read the state the proxy keeps already (R-MET-9, D-218).
 */
@Startup
@ApplicationScoped
public class ProxyMetrics {

    static final String BUILD_INFO = "switchyard.build.info";
    static final String MODE = "switchyard.mode";
    static final String CAPTURE_DESIRED = "switchyard.capture.desired";
    static final String CLUSTER_READY = "switchyard.cluster.ready";
    static final String CLUSTER_CAPTURE = "switchyard.cluster.capture";
    static final String QUEUE_BATCHES = "switchyard.queue.batches";
    static final String QUEUE_BYTES = "switchyard.queue.bytes";
    static final String QUEUE_OLDEST_AGE = "switchyard.queue.oldest.age";
    static final String QUEUE_LIMIT = "switchyard.queue.limit";
    static final String QUEUE_RECEIVED = "switchyard.queue.received";
    static final String QUEUE_DROPPED = "switchyard.queue.dropped.items";
    static final String DELIVERY_ATTEMPTS = "switchyard.delivery.attempts";
    static final String DELIVERY_SLOT = "switchyard.delivery.slot";
    static final String DELIVERY_CONCURRENCY = "switchyard.delivery.concurrency";
    static final String REPLICATION_LAG = "switchyard.replication.lag";
    /** Around the default forward timeout, 200 ms; not configurable (R-MET-11). */
    private static final Duration[] LAG_BUCKETS = {Duration.ofMillis(25), Duration.ofMillis(50), Duration.ofMillis(100), Duration.ofMillis(200),
        Duration.ofMillis(500), Duration.ofMillis(1000)};
    static final String HOLD_REQUESTS = "switchyard.hold.requests";
    static final String WRITES_REFUSED = "switchyard.writes.refused";
    static final String WRITES_UNKNOWN = "switchyard.writes.unknown";
    static final String UNKNOWN = "UNKNOWN";

    private final Map<ClusterName, Map<Boolean, Timer>> lags = new EnumMap<>(ClusterName.class);
    private final Clock clock;
    private final MeterRegistry registry;
    private final Map<ClusterName, Map<Boolean, Counter>> holds = new EnumMap<>(ClusterName.class);
    private final Map<ClusterName, Counter> accepted = new EnumMap<>(ClusterName.class);
    private final Map<ClusterName, Counter> rejected = new EnumMap<>(ClusterName.class);
    private final Map<ClusterName, Counter> parked = new EnumMap<>(ClusterName.class);
    private final Map<ClusterName, Counter> slotSeconds = new EnumMap<>(ClusterName.class);
    private final Map<ClusterName, Map<DeliveryOutcome, Counter>> attempts = new EnumMap<>(ClusterName.class);

    @Inject
    public ProxyMetrics(MeterRegistry registry, StateStore states, ReadinessMonitor readiness, CaptureMonitor captures,
            SwitchyardEventStore store, SwitchyardConfig config, Clock clock,
            @ConfigProperty(name = "quarkus.application.version") String version) {
        this(registry, version, states, readiness, captures::observed, store, config, clock);
    }

    ProxyMetrics(MeterRegistry registry, String version, StateStore states, ReadinessMonitor readiness,
            Function<ClusterName, CaptureMonitor.Observed> observed, SwitchyardEventStore store, SwitchyardConfig config, Clock clock) {
        this.clock = clock;
        this.registry = registry;
        registerState(registry, version, states, readiness, observed);
        registerQueues(registry, store, config, clock);
    }

    /** Counts a batch the queue accepted or refused because it was full. */
    void received(ClusterName target, boolean accepted) {
        (accepted ? this.accepted : rejected).get(target).increment();
    }

    /** Counts a batch from a cluster behind its spill whose items the queue parked or dropped all, so that it took no {@code seqId} (R-PRX-84, R-MET-10). */
    void receivedParked(ClusterName target) {
        parked.get(target).increment();
    }

    /** Counts a delivery attempt: {@code APPLIED} as delivered, {@code QUEUED} as retried and {@code FAILED} as failed. */
    void attempt(ClusterName target, DeliveryOutcome outcome) {
        attempts.get(target).get(outcome).increment();
    }

    /** Records the replication lag of a batch applied at the target, when it found no batch waiting at its acceptance (R-MET-11, D-217). */
    void replicated(ClusterName target, QueuedBatch queued) {
        if (queued.fresh()) {
            Duration lag = Duration.between(queued.acceptedAt(), clock.instant());
            lags.get(target).get(queued.draining()).record(lag.isNegative() ? Duration.ZERO : lag);
        }
    }

    /** Counts a held request that ended with the batch applied ({@code released}) or with the hold timeout. */
    void held(ClusterName target, boolean timedOut) {
        holds.get(target).get(timedOut).increment();
    }

    /** Counts a refused write by the name of the rule that refused it, or the bounded key of an unknown write (R-MET-15, R-MET-16). */
    void writeRefused(String rule) {
        Counter.builder(WRITES_REFUSED).tag("rule", rule).description("Writes refused during the freeze, by rule or by the key of an unknown write")
                .register(registry).increment();
    }

    /** Counts an unknown write forwarded while Switchyard sleeps, by its bounded key (R-MET-16). */
    void writeUnknown(String key) {
        Counter.builder(WRITES_UNKNOWN).tag("key", key).description("Unknown writes forwarded while Switchyard sleeps, by key")
                .register(registry).increment();
    }

    /** Adds the time a delivery held its slot. */
    void slotUsed(ClusterName target, long nanos) {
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
            accepted.put(target, receivedCounter(registry, tag, "accepted"));
            rejected.put(target, receivedCounter(registry, tag, "rejected"));
            parked.put(target, receivedCounter(registry, tag, "parked"));
            FunctionCounter.builder(QUEUE_DROPPED, store, s -> s.stats(target).droppedItems()).tag("target", tag)
                    .description("Items dropped because a logout overtook them").register(registry);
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
            Map<Boolean, Counter> perHold = new java.util.HashMap<>();
            for (boolean timeout : new boolean[] {true, false}) {
                perHold.put(timeout, Counter.builder(HOLD_REQUESTS).tag("target", tag).tag("outcome", timeout ? "timeout" : "released")
                        .description("Requests held for a batch to apply, by outcome").register(registry));
            }
            holds.put(target, perHold);
            slotSeconds.put(target, Counter.builder(DELIVERY_SLOT).tag("target", tag).baseUnit("seconds")
                    .description("The seconds that delivery slots were in use, summed over all slots").register(registry));
            Gauge.builder(DELIVERY_CONCURRENCY, () -> config.delivery().concurrency()).tag("target", tag)
                    .description("The configured number of concurrent deliveries").register(registry);
        }
    }

    private static Counter receivedCounter(MeterRegistry registry, String target, String outcome) {
        return Counter.builder(QUEUE_RECEIVED).tag("target", target).tag("outcome", outcome)
                .description("Batches the queue received, by outcome").register(registry);
    }

    private static Counter attemptCounter(MeterRegistry registry, String target, String outcome) {
        return Counter.builder(DELIVERY_ATTEMPTS).tag("target", target).tag("outcome", outcome)
                .description("Delivery attempts, by outcome; a batch given up counts as failed").register(registry);
    }

    private static void registerState(MeterRegistry registry, String version, StateStore states, ReadinessMonitor readiness,
            Function<ClusterName, CaptureMonitor.Observed> observed) {
        Gauge.builder(BUILD_INFO, () -> 1).tag("version", version)
                .description("The version of the Switchyard proxy").register(registry);
        for (Mode mode : Mode.values()) {
            Gauge.builder(MODE, () -> states.current().mode() == mode ? 1 : 0).tag("state", mode.name())
                    .description("1 for the proxy's current mode, 0 for the others").register(registry);
        }
        for (CaptureState state : CaptureState.values()) {
            Gauge.builder(CAPTURE_DESIRED, () -> states.current().capture() == state ? 1 : 0).tag("state", state.name())
                    .description("1 for the capture state the proxy wants, 0 for the other, both 0 while it is unknown").register(registry);
        }
        for (ClusterName cluster : ClusterName.values()) {
            for (boolean ready : new boolean[] {true, false}) {
                Gauge.builder(CLUSTER_READY, () -> readiness.isReady(cluster) == ready ? 1 : 0)
                        .tag("cluster", cluster.name()).tag("state", ready ? "ready" : "not_ready")
                        .description("1 for the cluster's readiness, 0 for the other").register(registry);
            }
            for (String state : new String[] {CaptureState.RECORDING.name(), CaptureState.SLEEPING.name(), UNKNOWN}) {
                Gauge.builder(CLUSTER_CAPTURE, () -> capture(observed.apply(cluster)).equals(state) ? 1 : 0)
                        .tag("cluster", cluster.name()).tag("state", state)
                        .description("1 for the capture state the cluster reports, UNKNOWN while it is unreachable").register(registry);
            }
        }
    }

    private static String capture(CaptureMonitor.Observed observed) {
        if (!observed.reachable() || observed.report() == null || observed.report().record() == null) {
            return UNKNOWN;
        }
        return observed.report().record().state().name();
    }
}
