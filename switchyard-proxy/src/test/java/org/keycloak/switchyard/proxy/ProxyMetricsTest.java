// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.RandomAccessFile;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.prometheus.PrometheusConfig;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureReport;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.proxy.common.ConfigTest;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.ObservedCapture;
import org.keycloak.switchyard.proxy.common.QueuedBatch;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.ingestion.InMemorySequencer;
import org.keycloak.switchyard.proxy.queue.InMemoryEventStore;
import org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest;
import org.keycloak.switchyard.proxy.queue.ParkedKeyResync;
import org.keycloak.switchyard.proxy.queue.SpillCipher;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.state.InMemoryStateStore;

public class ProxyMetricsTest {

    private final MeterRegistry registry = new SimpleMeterRegistry();
    private final InMemoryStateStore states = new InMemoryStateStore(Mode.BLUE, Clock.systemUTC());
    private final ReadinessMonitor readiness = new ReadinessMonitor();
    private final Map<ClusterName, ObservedCapture> observed = new EnumMap<>(ClusterName.class);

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
    public static ProxyMetrics create(MeterRegistry registry, SwitchyardConfig config, SwitchyardEventStore store) {
        return new ProxyMetrics(registry, "test", new InMemoryStateStore(Mode.BLUE, Clock.systemUTC()), new ReadinessMonitor(),
                cluster -> new ObservedCapture(null, false, "not yet"), store, config, Clock.systemUTC());
    }

    @BeforeEach
    void register() {
        for (ClusterName cluster : ClusterName.values()) {
            observed.put(cluster, new ObservedCapture(null, false, "not yet"));
        }
        metrics = new ProxyMetrics(registry, "1.2.3", states, readiness, observed::get, store, config, clock);
    }

    private double value(String name, String... tags) {
        return registry.get(name).tags(tags).gauge().value();
    }

    private static ObservedCapture reported(ClusterName cluster, CaptureState state) {
        return new ObservedCapture(new CaptureReport(cluster, new CaptureRecord(state, null), true, 0L, 1000L), true, null);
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
        observed.put(ClusterName.BLUE, new ObservedCapture(observed.get(ClusterName.BLUE).report(), false, "down"));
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

    /** The bean passes a method reference that only the meter holds, so a garbage collection must not drop it from the scrape. */
    @Test
    void parkedResyncsSurviveAGarbageCollection() throws InterruptedException {
        MeterRegistry own = new SimpleMeterRegistry();
        long failed = 7;
        // a lambda that captures a value is a new object, as the bean's method reference is; one that captures nothing the JVM keeps
        var metrics = new ProxyMetrics(own, "1.2.3", states, readiness, observed::get, store, config, clock, (cluster, outcome) -> failed);
        var weak = new java.lang.ref.WeakReference<>(new Object());
        for (int i = 0; i < 50 && weak.get() != null; i++) {
            System.gc();
            Thread.sleep(10);
        }
        assertEquals(7, own.get("switchyard.parked.resync").tags("source", "GREEN", "outcome", "failed").functionCounter().count());
        java.lang.ref.Reference.reachabilityFence(metrics);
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
        rendered.replicated(ClusterName.GREEN, new QueuedBatch(1, batch, io.opentelemetry.context.Context.root(), now.minusMillis(300), true, false, 0));
        rendered.replicated(ClusterName.GREEN, new QueuedBatch(2, batch, io.opentelemetry.context.Context.root(), now.minusMillis(20), true, true, 0));
        rendered.replicated(ClusterName.GREEN, new QueuedBatch(3, batch, io.opentelemetry.context.Context.root(), now.minusMillis(5000), false, false, 0));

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

    @TempDir
    Path dir;

    private static void await(Callable<Boolean> condition) {
        Awaitility.await().pollInterval(Duration.ofMillis(2)).until(condition);
    }

    @Test
    void spillMetersReadTheStoreAndTheWriterAndTheResyncs() throws Exception {
        var spilling = new InMemoryEventStore(new InMemorySequencer(), clock, dir, new ObjectMapper().findAndRegisterModules());
        var resyncs = new java.util.concurrent.atomic.AtomicLong();
        var spillRegistry = new SimpleMeterRegistry();
        var limits = new SwitchyardEventStore.Limits(300, 16L * 1024 * 1024 + 100_000, true);
        try {
            new ProxyMetrics(spillRegistry, "1.2.3", states, readiness, observed::get, spilling, config, clock,
                    (cluster, outcome) -> cluster == ClusterName.GREEN && outcome == ParkedKeyResync.Outcome.RETRIED ? resyncs.get() : 0L);
            for (int i = 0; i < 5; i++) {
                spilling.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "b" + i), 100, limits, false);
            }
            await(() -> spilling.stats(ClusterName.GREEN).unreadBytes() > 0 && spillRegistry.get("switchyard.spill.write").tag("target", "GREEN").timer().count() == 2);

            for (ClusterName source : ClusterName.values()) {
                for (var series : new String[][] {{"USER_UPSERT", "parked"}, {"FEDERATED_USER_UPSERT", "parked"}, {"USER_SESSIONS", "parked"},
                        {"SESSION_SYNC", "parked"}, {"SINGLE_USE_PUT", "dropped"}, {"TOKEN_REVOKE", "forwarded"}, {"STORED_EVENT", "forwarded"},
                        {"STORED_ADMIN_EVENT", "forwarded"}, {"SESSION_LOGOUT", "forwarded"}, {"SESSION_LOGOUT", "echoed"}, {"USER_LOGOUT", "echoed"},
                        {"GRANT_REVOKE", "echoed"}, {"SINGLE_USE_REMOVE", "echoed"}, {"USER_DELETE", "forwarded"}, {"USER_DELETE", "echoed"}}) {
                    assertEquals(0, spillRegistry.get("switchyard.behind.spill.items").tags("source", source.name(), "type", series[0], "action", series[1])
                            .functionCounter().count());
                }
            }
            assertTrue(spillRegistry.find("switchyard.behind.spill.items").tags("type", "TOKEN_REVOKE", "action", "echoed").functionCounters().isEmpty());
            assertTrue(spillRegistry.find("switchyard.behind.spill.items").tags("type", "USER_UPSERT", "action", "forwarded").functionCounters().isEmpty());

            var stats = spilling.stats(ClusterName.GREEN);
            assertEquals(300, spillRegistry.get("switchyard.queue.memory").tag("target", "GREEN").gauge().value());
            assertEquals(0, spillRegistry.get("switchyard.queue.memory").tag("target", "BLUE").gauge().value());
            assertEquals(config.queue().memorySize().asLongValue(), spillRegistry.get("switchyard.queue.memory.limit").tag("target", "GREEN").gauge().value());
            assertEquals(config.queue().memorySize().asLongValue(), spillRegistry.get("switchyard.queue.memory.limit").tag("target", "BLUE").gauge().value());
            assertTrue(stats.diskBytes() > 0);
            assertEquals(stats.diskBytes(), spillRegistry.get("switchyard.spill.disk").tag("target", "GREEN").gauge().value());
            assertEquals(stats.unreadBytes(), spillRegistry.get("switchyard.spill.unread").tag("target", "GREEN").gauge().value());
            assertTrue(stats.unreadBytes() > 0 && stats.unreadBytes() <= stats.diskBytes());
            var write = spillRegistry.get("switchyard.spill.write").tag("target", "GREEN").timer();
            assertTrue(write.totalTime(java.util.concurrent.TimeUnit.NANOSECONDS) > 0 && write.max(java.util.concurrent.TimeUnit.NANOSECONDS) > 0);
            assertEquals(0, spillRegistry.get("switchyard.spill.write").tag("target", "BLUE").timer().count());

            spilling.store(InMemoryEventStoreTest.itemBatch(ClusterName.GREEN, InMemoryEventStoreTest.upsert("u1"), new org.keycloak.switchyard.common.UserLogout("u2")),
                    1, new SwitchyardEventStore.Limits(1_000_000, 1_000_000, false, true), false);
            await(() -> spilling.stats(ClusterName.GREEN).keyBytes() > 0);
            assertEquals(1, spillRegistry.get("switchyard.parked.keys").tag("source", "GREEN").gauge().value());
            assertEquals(0, spillRegistry.get("switchyard.parked.keys").tag("source", "BLUE").gauge().value());
            assertEquals(1, spillRegistry.get("switchyard.behind.spill.items")
                    .tags("source", "GREEN", "type", "USER_UPSERT", "action", "parked").functionCounter().count());
            assertEquals(1, spillRegistry.get("switchyard.behind.spill.items")
                    .tags("source", "GREEN", "type", "USER_LOGOUT", "action", "forwarded").functionCounter().count());
            assertEquals(1, spillRegistry.get("switchyard.behind.spill.items")
                    .tags("source", "GREEN", "type", "USER_LOGOUT", "action", "echoed").functionCounter().count());
            assertEquals(0, spillRegistry.get("switchyard.behind.spill.items")
                    .tags("source", "BLUE", "type", "USER_UPSERT", "action", "parked").functionCounter().count());

            resyncs.set(3);
            assertEquals(3, spillRegistry.get("switchyard.parked.resync").tags("source", "GREEN", "outcome", "retried").functionCounter().count());
            assertEquals(0, spillRegistry.get("switchyard.parked.resync").tags("source", "GREEN", "outcome", "accepted").functionCounter().count());
            assertEquals(0, spillRegistry.get("switchyard.parked.resync").tags("source", "GREEN", "outcome", "failed").functionCounter().count());
            assertEquals(0, spillRegistry.get("switchyard.parked.keys.lost").tag("source", "GREEN").functionCounter().count());
            assertEquals(0, spillRegistry.get("switchyard.spill.lost.batches").tag("target", "GREEN").functionCounter().count());

            try (RandomAccessFile raf = new RandomAccessFile(dir.resolve("spill-GREEN-0.seg").toFile(), "rw")) {
                long offset = SpillCipher.HEADER_BYTES + SpillCipher.NONCE_BYTES + 3;
                raf.seek(offset);
                int b = raf.read();
                raf.seek(offset);
                raf.write(b ^ 0xff);
            }
            for (QueuedBatch claimed : spilling.claimNext(ClusterName.GREEN, 10)) {
                spilling.complete(claimed.seqId(), DeliveryOutcome.APPLIED, null);
            }
            await(() -> {
                for (QueuedBatch claimed : spilling.claimNext(ClusterName.GREEN, 10)) {
                    spilling.complete(claimed.seqId(), DeliveryOutcome.APPLIED, null);
                }
                return spilling.stats(ClusterName.GREEN).lostBatches() > 0;
            });
            assertEquals(spilling.stats(ClusterName.GREEN).lostBatches(),
                    (long) spillRegistry.get("switchyard.spill.lost.batches").tag("target", "GREEN").functionCounter().count());
        } finally {
            spilling.close();
        }
    }

    @Test
    void lostKeysAreCountedPerSourceCluster() {
        var spilling = new InMemoryEventStore(new InMemorySequencer(), clock, dir, new ObjectMapper().findAndRegisterModules());
        var spillRegistry = new SimpleMeterRegistry();
        var limits = new SwitchyardEventStore.Limits(300, 16L * 1024 * 1024 + 100_000, true);
        try {
            new ProxyMetrics(spillRegistry, "1.2.3", states, readiness, observed::get, spilling, config, clock);
            for (int i = 0; i < 5; i++) {
                spilling.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "b" + i), 100, limits, false);
            }
            spilling.channelWrite = (channel, buffer, position) -> {
                throw new java.io.IOException("No space left on device");
            };
            spilling.store(InMemoryEventStoreTest.itemBatch(ClusterName.GREEN, InMemoryEventStoreTest.upsert("u1")), 1,
                    new SwitchyardEventStore.Limits(1_000_000, 1_000_000, false, true), false);
            await(() -> spilling.stats(ClusterName.GREEN).lostKeys() == 1);
            assertEquals(1, spillRegistry.get("switchyard.parked.keys.lost").tag("source", "GREEN").functionCounter().count());
            assertEquals(0, spillRegistry.get("switchyard.parked.keys.lost").tag("source", "BLUE").functionCounter().count());
        } finally {
            spilling.close();
        }
    }
}
