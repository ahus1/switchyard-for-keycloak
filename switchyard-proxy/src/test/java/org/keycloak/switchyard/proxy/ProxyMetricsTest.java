// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureReport;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.SessionLogout;
import io.micrometer.prometheus.PrometheusConfig;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import java.util.List;
import java.util.UUID;

class ProxyMetricsTest {

    private final MeterRegistry registry = new SimpleMeterRegistry();
    private final InMemoryStateStore states = new InMemoryStateStore(Mode.BLUE, Clock.systemUTC());
    private final ReadinessMonitor readiness = new ReadinessMonitor();
    private final Map<ClusterName, CaptureMonitor.Observed> observed = new EnumMap<>(ClusterName.class);

    private final InMemoryEventStoreTest.TestClock clock = new InMemoryEventStoreTest.TestClock();
    private final InMemoryEventStore store = new InMemoryEventStore(new InMemorySequencer(), clock);
    private final SwitchyardConfig config = ConfigTest.map(withOverrides());
    private ProxyMetrics metrics;

    private static Map<String, String> withOverrides() {
        Map<String, String> properties = new java.util.HashMap<>(ConfigTest.REQUIRED);
        properties.put("switchyard.queue.max-size", "1000");
        properties.put("switchyard.delivery.concurrency", "5");
        return properties;
    }

    /** The proxy's meters over an empty state, for the tests of the classes that count. */
    static ProxyMetrics create(MeterRegistry registry, SwitchyardConfig config, SwitchyardEventStore store) {
        return new ProxyMetrics(registry, "test", new InMemoryStateStore(Mode.BLUE, Clock.systemUTC()), new ReadinessMonitor(),
                cluster -> new CaptureMonitor.Observed(null, false, "not yet"), store, config, Clock.systemUTC());
    }

    @BeforeEach
    void register() {
        for (ClusterName cluster : ClusterName.values()) {
            observed.put(cluster, new CaptureMonitor.Observed(null, false, "not yet"));
        }
        metrics = new ProxyMetrics(registry, "1.2.3", states, readiness, observed::get, store, config, clock);
    }

    private double value(String name, String... tags) {
        return registry.get(name).tags(tags).gauge().value();
    }

    private static CaptureMonitor.Observed reported(ClusterName cluster, CaptureState state) {
        return new CaptureMonitor.Observed(new CaptureReport(cluster, new CaptureRecord(state, null), true, 0L, 1000L), true, null);
    }

    @Test
    void buildInfoCarriesTheVersion() {
        assertEquals(1, value("switchyard.build.info", "version", "1.2.3"));
    }

    @Test
    void modeIsOneForTheCurrentModeOnly() {
        assertEquals(1, value("switchyard.mode", "state", "BLUE"));
        assertEquals(0, value("switchyard.mode", "state", "GREEN"));
        states.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test");
        assertEquals(0, value("switchyard.mode", "state", "BLUE"));
        assertEquals(1, value("switchyard.mode", "state", "DRAINING_TO_GREEN"));
        states.compareAndSet(Mode.DRAINING_TO_GREEN, Mode.GREEN, "test");
        assertEquals(1, value("switchyard.mode", "state", "GREEN"));
        assertEquals(0, value("switchyard.mode", "state", "DRAINING_TO_GREEN"));
        assertEquals(0, value("switchyard.mode", "state", "DRAINING_TO_BLUE"));
    }

    @Test
    void desiredCaptureIsZeroForBothWhileUnknown() {
        if (states.current().capture() == null) {
            assertEquals(0, value("switchyard.capture.desired", "state", "RECORDING"));
            assertEquals(0, value("switchyard.capture.desired", "state", "SLEEPING"));
        }
        states.setCapture(CaptureState.RECORDING, "test");
        assertEquals(1, value("switchyard.capture.desired", "state", "RECORDING"));
        assertEquals(0, value("switchyard.capture.desired", "state", "SLEEPING"));
        states.setCapture(CaptureState.SLEEPING, "test");
        assertEquals(0, value("switchyard.capture.desired", "state", "RECORDING"));
        assertEquals(1, value("switchyard.capture.desired", "state", "SLEEPING"));
    }

    @Test
    void clusterReadinessIsPerCluster() {
        assertEquals(0, value("switchyard.cluster.ready", "cluster", "BLUE", "state", "ready"));
        assertEquals(1, value("switchyard.cluster.ready", "cluster", "BLUE", "state", "not_ready"));
        readiness.update(ClusterName.BLUE, true);
        assertEquals(1, value("switchyard.cluster.ready", "cluster", "BLUE", "state", "ready"));
        assertEquals(0, value("switchyard.cluster.ready", "cluster", "BLUE", "state", "not_ready"));
        assertEquals(1, value("switchyard.cluster.ready", "cluster", "GREEN", "state", "not_ready"));
    }

    @Test
    void clusterCaptureIsUnknownWhileUnreachable() {
        assertEquals(1, value("switchyard.cluster.capture", "cluster", "BLUE", "state", "UNKNOWN"));
        observed.put(ClusterName.BLUE, reported(ClusterName.BLUE, CaptureState.RECORDING));
        observed.put(ClusterName.GREEN, reported(ClusterName.GREEN, CaptureState.SLEEPING));
        assertEquals(1, value("switchyard.cluster.capture", "cluster", "BLUE", "state", "RECORDING"));
        assertEquals(0, value("switchyard.cluster.capture", "cluster", "BLUE", "state", "SLEEPING"));
        assertEquals(0, value("switchyard.cluster.capture", "cluster", "BLUE", "state", "UNKNOWN"));
        assertEquals(1, value("switchyard.cluster.capture", "cluster", "GREEN", "state", "SLEEPING"));
        observed.put(ClusterName.BLUE, new CaptureMonitor.Observed(observed.get(ClusterName.BLUE).report(), false, "down"));
        assertEquals(1, value("switchyard.cluster.capture", "cluster", "BLUE", "state", "UNKNOWN"));
        assertEquals(0, value("switchyard.cluster.capture", "cluster", "BLUE", "state", "RECORDING"));
    }

    private static SwitchyardBatch batch(String user, String session) {
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "0123456789abcdef", "r", 1L,
                List.of(user), List.of(session), null, List.of(SwitchyardItem.of(new SessionLogout(session, user), TestBodies.NONCE, TestBodies.BODY)), null, null);
    }

    @Test
    void queueGaugesReadTheStoresCounts() {
        assertEquals(0, value("switchyard.queue.batches", "target", "GREEN"));
        assertEquals(0, value("switchyard.queue.oldest.age", "target", "GREEN"));
        assertEquals(1000, value("switchyard.queue.limit", "target", "GREEN"));
        assertEquals(5, value("switchyard.delivery.concurrency", "target", "BLUE"));

        store.store(batch("a", "a1"), 120, SwitchyardEventStore.Limits.inMemory(1000), false);
        clock.advance(Duration.ofSeconds(5));
        long second = store.store(batch("b", "b1"), 80, SwitchyardEventStore.Limits.inMemory(1000), false).seqIdOrThrow();
        store.claimNext(ClusterName.GREEN, 1);
        clock.advance(Duration.ofSeconds(2));

        assertEquals(2, value("switchyard.queue.batches", "target", "GREEN"));
        assertEquals(200, value("switchyard.queue.bytes", "target", "GREEN"));
        assertEquals(7, value("switchyard.queue.oldest.age", "target", "GREEN"));
        assertEquals(0, value("switchyard.queue.batches", "target", "BLUE"));
        assertTrue(second > 0);
    }

    @Test
    void droppedItemsFollowTheStore() {
        var dropped = registry.get("switchyard.queue.dropped.items").tag("target", "GREEN").functionCounter();
        assertEquals(0, dropped.count());
        store.store(batch("a", "a1"), 10, SwitchyardEventStore.Limits.inMemory(1000), false);
        store.claimNext(ClusterName.GREEN, 1);
        assertEquals(store.stats(ClusterName.GREEN).droppedItems(), (long) dropped.count());
    }

    @Test
    void receivedAndAttemptsAreCountedPerTargetAndOutcome() {
        metrics.received(ClusterName.GREEN, true);
        metrics.received(ClusterName.GREEN, true);
        metrics.received(ClusterName.GREEN, false);
        metrics.attempt(ClusterName.BLUE, DeliveryOutcome.APPLIED);
        metrics.attempt(ClusterName.BLUE, DeliveryOutcome.QUEUED);
        metrics.attempt(ClusterName.BLUE, DeliveryOutcome.QUEUED);
        metrics.attempt(ClusterName.BLUE, DeliveryOutcome.FAILED);
        metrics.slotUsed(ClusterName.BLUE, 1_500_000_000L);
        metrics.slotUsed(ClusterName.BLUE, 500_000_000L);

        assertEquals(2, registry.get("switchyard.queue.received").tags("target", "GREEN", "outcome", "accepted").counter().count());
        assertEquals(1, registry.get("switchyard.queue.received").tags("target", "GREEN", "outcome", "rejected").counter().count());
        assertEquals(0, registry.get("switchyard.queue.received").tags("target", "BLUE", "outcome", "accepted").counter().count());
        assertEquals(1, registry.get("switchyard.delivery.attempts").tags("target", "BLUE", "outcome", "delivered").counter().count());
        assertEquals(2, registry.get("switchyard.delivery.attempts").tags("target", "BLUE", "outcome", "retried").counter().count());
        assertEquals(1, registry.get("switchyard.delivery.attempts").tags("target", "BLUE", "outcome", "failed").counter().count());
        assertEquals(2, registry.get("switchyard.delivery.slot").tag("target", "BLUE").counter().count(), 1e-9);
    }

    @Test
    void prometheusRendersTheNamesOfTheMeterTable() {
        var prometheus = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        var rendered = new ProxyMetrics(prometheus, "1.2.3", states, readiness, observed::get, store, config, clock);
        rendered.attempt(ClusterName.GREEN, DeliveryOutcome.APPLIED);
        String text = prometheus.scrape();
        for (String name : new String[] {"switchyard_queue_batches{target=\"GREEN\",", "switchyard_queue_bytes{target=\"GREEN\",",
                "switchyard_queue_oldest_age_seconds{target=\"GREEN\",", "switchyard_queue_limit_bytes{target=\"GREEN\",",
                "switchyard_queue_received_total{outcome=\"accepted\",target=\"GREEN\",", "switchyard_queue_dropped_items_total{target=\"GREEN\",",
                "switchyard_delivery_attempts_total{outcome=\"delivered\",target=\"GREEN\",} 1.0",
                "switchyard_delivery_slot_seconds_total{target=\"GREEN\",", "switchyard_delivery_concurrency{target=\"GREEN\","}) {
            assertTrue(text.contains(name), name + "\n" + text);
        }
    }

    @Test
    void replicationLagCountsOnlyFreshBatchesPerDrainingValueInSixBuckets() {
        var prometheus = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        var rendered = new ProxyMetrics(prometheus, "1.2.3", states, readiness, observed::get, store, config, clock);
        var now = clock.instant();
        var batch = batch("a", "a1");
        rendered.replicated(ClusterName.GREEN, new QueuedBatch(1, batch, io.opentelemetry.context.Context.root(), now.minusMillis(300), true, false));
        rendered.replicated(ClusterName.GREEN, new QueuedBatch(2, batch, io.opentelemetry.context.Context.root(), now.minusMillis(20), true, true));
        rendered.replicated(ClusterName.GREEN, new QueuedBatch(3, batch, io.opentelemetry.context.Context.root(), now.minusMillis(5000), false, false));

        var idle = prometheus.get("switchyard.replication.lag").tags("target", "GREEN", "draining", "false").timer();
        var draining = prometheus.get("switchyard.replication.lag").tags("target", "GREEN", "draining", "true").timer();
        assertEquals(1, idle.count());
        assertEquals(0.3, idle.totalTime(java.util.concurrent.TimeUnit.SECONDS), 1e-9);
        assertEquals(1, draining.count());
        assertEquals(0, prometheus.get("switchyard.replication.lag").tags("target", "BLUE", "draining", "false").timer().count());
        assertEquals(List.of(0.025, 0.05, 0.1, 0.2, 0.5, 1.0), java.util.Arrays.stream(idle.takeSnapshot().histogramCounts())
                .map(c -> c.bucket(java.util.concurrent.TimeUnit.SECONDS)).toList());
        String text = prometheus.scrape();
        for (String le : new String[] {"0.025", "0.05", "0.1", "0.2", "0.5", "1.0"}) {
            assertTrue(text.contains("switchyard_replication_lag_seconds_bucket{draining=\"false\",target=\"GREEN\",le=\"" + le + "\","), le + "\n" + text);
        }
    }
}
