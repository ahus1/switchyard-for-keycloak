// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.batch;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.federatedUpsert;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.itemBatch;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.items;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.sync;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.upsert;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.SimpleFormatter;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.GrantRevoke;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.common.SingleUseRemove;
import org.keycloak.switchyard.common.StoredEvent;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.TokenRevoke;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserLogout;
import org.keycloak.switchyard.common.UserSessions;
import org.keycloak.switchyard.proxy.common.QueuedBatch;
import org.keycloak.switchyard.proxy.ingestion.InMemorySequencer;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore.BehindAction;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore.Limits;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore.Rejection;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore.Stored;

/**
 * A cluster behind its spill, as GREEN while BLUE is served: the queue for GREEN spills, and what GREEN writes meanwhile is refused or forwarded and echoed
 * (R-PRX-82 … R-PRX-85, R-LOG-9, R-MET-10, D-226).
 */
class BehindSpillTest {

    private static final ClusterName BEHIND = ClusterName.GREEN;
    private static final Limits THREE = new Limits(300, 16L * 1024 * 1024 + 100_000, true);
    private static final Limits FROM_BEHIND = new Limits(1_000_000, 1_000_000, false, true);
    private static final Limits FROM_SERVED = new Limits(1_000_000, 1_000_000, false, false);

    @TempDir
    Path dir;

    private final InMemoryEventStoreTest.TestClock clock = new InMemoryEventStoreTest.TestClock();
    private InMemoryEventStore store;

    @BeforeEach
    void open() {
        store = new InMemoryEventStore(new InMemorySequencer(), clock, dir, new ObjectMapper().findAndRegisterModules());
    }

    @AfterEach
    void close() {
        store.close();
    }

    private static void await(String what, Callable<Boolean> condition) {
        Awaitility.await(what).pollInterval(Duration.ofMillis(2)).until(condition);
    }

    /** Five batches from BLUE for GREEN: three stay in memory and two spill, so GREEN is behind its spill until they are delivered. */
    private List<Long> spillGreen() {
        List<Long> seqIds = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            seqIds.add(store.store(batch(ClusterName.BLUE, "b" + i), 100, THREE, false).seqIdOrThrow());
        }
        assertTrue(store.behindSpill(BEHIND));
        return seqIds;
    }

    private Stored fromBehind(SwitchyardBatch batch) {
        return store.store(batch, 1, FROM_BEHIND, false);
    }

    private static SwitchyardBatch green(org.keycloak.switchyard.common.SwitchyardPayload... payloads) {
        return itemBatch(ClusterName.GREEN, payloads);
    }

    private static List<String> types(List<SwitchyardItem> items) {
        return items.stream().map(SwitchyardItem::type).toList();
    }

    /** Delivers everything queued for GREEN in order and returns it. */
    private List<QueuedBatch> deliverGreen(int expected) {
        List<QueuedBatch> delivered = new ArrayList<>();
        Awaitility.await().pollInSameThread().pollInterval(Duration.ofMillis(1)).untilAsserted(() -> {
            for (QueuedBatch claimed : store.claimNext(BEHIND, expected - delivered.size())) {
                delivered.add(claimed);
                store.complete(claimed.seqId(), DeliveryOutcome.APPLIED, null);
            }
            assertTrue(delivered.size() >= expected, () -> "delivered " + delivered.stream().map(QueuedBatch::seqId).toList());
        });
        return delivered;
    }

    private long behind(TargetStats stats, String type, BehindAction action) {
        return stats.behindSpillItems().getOrDefault(new TargetStats.ItemAction(type, action), 0L);
    }

    @Test
    void forwardsTheTerminalAndAppendOnlyItemsAndEchoesTheTerminalOnes() {
        spillGreen();
        SwitchyardBatch incoming = green(new SessionLogout("s5", "u5"), new UserLogout("u6"), new GrantRevoke("u7", "c", true), new TokenRevoke("t", 10L),
                new SingleUseRemove("k2"), new UserDelete("u8"), new StoredEvent(new StoredEvent.Event("e1", 1L, "LOGIN", "realm", null, "u9", null, null, null, null)));

        Stored stored = fromBehind(incoming);

        assertTrue(stored.accepted());
        List<SwitchyardItem> forwarded = store.open(ClusterName.BLUE).getFirst().batch().items();
        assertEquals(List.of("SESSION_LOGOUT", "USER_LOGOUT", "GRANT_REVOKE", "TOKEN_REVOKE", "SINGLE_USE_REMOVE", "USER_DELETE", "STORED_EVENT"), types(forwarded));

        List<QueuedBatch> inGreen = deliverGreen(6);
        QueuedBatch echo = inGreen.getLast();
        assertEquals(ClusterName.BLUE, echo.batch().sourceCluster());
        assertEquals(List.of("SESSION_LOGOUT", "USER_LOGOUT", "GRANT_REVOKE", "SINGLE_USE_REMOVE", "USER_DELETE"), types(echo.batch().items()), "never a token revoke");

        TargetStats stats = store.stats(BEHIND);
        assertEquals(5, stats.echoedLogouts());
        for (String type : List.of("SESSION_LOGOUT", "USER_LOGOUT", "GRANT_REVOKE", "SINGLE_USE_REMOVE", "USER_DELETE")) {
            assertEquals(1, behind(stats, type, BehindAction.ECHOED), type);
            assertEquals(1, behind(stats, type, BehindAction.FORWARDED), type);
        }
        assertEquals(1, behind(stats, "TOKEN_REVOKE", BehindAction.FORWARDED));
        assertEquals(0, behind(stats, "TOKEN_REVOKE", BehindAction.ECHOED));
        assertEquals(1, behind(stats, "STORED_EVENT", BehindAction.FORWARDED));
    }

    @Test
    void aClusterThatIsNotBehindItsSpillOrIsServedIsNotRefused() {
        SwitchyardBatch incoming = green(upsert("u1"), new SingleUsePut("k", 10L, null), new UserLogout("u1"));
        assertTrue(fromBehind(incoming).accepted(), "not behind: its queue holds nothing spilled");
        assertEquals(3, store.open(ClusterName.BLUE).getFirst().batch().items().size());
        assertFalse(store.behindSpill(BEHIND));

        spillGreen();
        assertTrue(store.store(incoming, 1, FROM_SERVED, false).accepted());
        assertEquals(3, store.open(ClusterName.BLUE).get(1).batch().items().size(), "the proxy routes traffic to it");
    }

    @Test
    void theEchoIsQueuedBehindTheSpilledBatchesOfItsSourceCluster() {
        List<Long> spilled = spillGreen();

        fromBehind(green(new SessionLogout("s1", "u1")));

        List<QueuedBatch> inGreen = deliverGreen(6);
        assertEquals(spilled, inGreen.subList(0, 5).stream().map(QueuedBatch::seqId).toList());
        assertTrue(inGreen.getLast().seqId() > spilled.getLast());
        assertEquals(List.of("SESSION_LOGOUT"), types(inGreen.getLast().batch().items()));
        assertEquals(1, store.open(ClusterName.BLUE).size(), "and the logout is forwarded to BLUE as well");
    }

    // R-PRX-164
    @Test
    void aBatchWithASnapshotASingleUsePutOrAnUnknownItemIsRefusedWholeAndChangesNothing() {
        List<Long> spilled = spillGreen();
        SwitchyardItem unknown = items(new UserLogout("u9")).getFirst();
        unknown = new SwitchyardItem("FUTURE_TYPE", unknown.clear(), unknown.nonce(), unknown.body(), null, null);
        List<SwitchyardBatch> refused = List.of(green(upsert("u1")), green(federatedUpsert("u2")), green(new UserSessions("u3", List.of("s3"), List.of())),
                green(sync("s1", "u1", false)), green(new SingleUsePut("k", 10L, null)), green(new UserLogout("u1"), new SingleUsePut("k", 10L, null)),
                green(new SessionLogout("s2", "u2"), upsert("u2")), new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.GREEN, "26.6.4",
                        "0123456789abcdef", "realm", 0L, List.of(), List.of(), List.of(), List.of(unknown), null, null, null));
        long pending = store.stats(ClusterName.BLUE).pending();

        for (SwitchyardBatch batch : refused) {
            Stored stored = fromBehind(batch);
            assertEquals(Rejection.BEHIND_SPILL, stored.rejection(), batch.items().getFirst().type());
            assertFalse(stored.accepted());
        }

        assertEquals(spilled.getLast() + 1, store.store(batch(ClusterName.BLUE, "next"), 100, THREE, false).seqIdOrThrow(), "no seqId was taken");
        assertEquals(pending, store.stats(ClusterName.BLUE).pending());
        assertEquals(0, store.stats(ClusterName.BLUE).rejected());
        assertEquals(0, store.stats(BEHIND).echoedLogouts(), "the terminal items of a refused batch are not echoed");
        assertEquals(2, behind(store.stats(BEHIND), "USER_UPSERT", BehindAction.REFUSED));
        assertEquals(1, behind(store.stats(BEHIND), "FUTURE_TYPE", BehindAction.REFUSED));
    }

    @Test
    void anEmptyBatchIsQueuedAsBefore() {
        spillGreen();
        assertTrue(fromBehind(green()).accepted());
    }

    /** A write seam whose writes wait at a gate and fail on demand, set before any file is created. */
    private final class Gate {
        volatile CountDownLatch release;
        volatile boolean fail;

        Gate() {
            store.channelWrite = (channel, buffer, position) -> {
                CountDownLatch latch = release;
                if (latch != null) {
                    try {
                        latch.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        throw new IOException(e);
                    }
                }
                if (fail) {
                    throw new IOException("No space left on device");
                }
                return channel.write(buffer, position);
            };
        }
    }

    private static void corrupt(Path file) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw")) {
            long offset = SpillCipher.HEADER_BYTES + SpillCipher.NONCE_BYTES + 3;
            raf.seek(offset);
            int b = raf.read();
            raf.seek(offset);
            raf.write(b ^ 0xff);
        }
    }

    @Test
    void anEchoIntoASpillingSourceWhoseWriterIsAtItsBoundRefusesTheBatchWithoutChangingAnything() {
        var gate = new Gate();
        gate.release = new CountDownLatch(1);
        store.maxHandoffs = 2;
        try {
            for (int i = 0; i < 5; i++) {
                assertTrue(store.store(batch(ClusterName.BLUE, "b" + i), 100, THREE, false).accepted());
            }
            int open = store.open(ClusterName.BLUE).size();

            Stored refused = fromBehind(green(new UserLogout("u1"), new SessionLogout("s1", "u1")));

            assertEquals(Rejection.WRITER_BEHIND, refused.rejection());
            assertEquals(open, store.open(ClusterName.BLUE).size());
            assertEquals(Rejection.BEHIND_SPILL, fromBehind(green(upsert("u2"))).rejection());

            for (int i = 0; i < 5; i++) {
                assertTrue(store.store(itemBatch(ClusterName.GREEN, new SessionLogout("g" + i, "u")), 100, THREE, false).accepted());
            }
            Limits roomy = new Limits(1_000_000, 17_000_000, true);
            assertEquals(Rejection.WRITER_BEHIND, store.store(itemBatch(ClusterName.BLUE, new SessionLogout("s2", "u")), 1, roomy, true).rejection(),
                    "the draining echo has no room either");
        } finally {
            gate.release.countDown();
        }
    }

    @Test
    void aSpillFaultKeepsTheClusterBehindItsSpillAcrossAPurge() throws Exception {
        spillGreen();
        fromBehind(green(upsert("u1")));
        Path segment = dir.resolve("spill-GREEN-0.seg");
        await("the records written", () -> Files.exists(segment) && Files.size(segment) > 100);
        corrupt(segment);

        for (QueuedBatch claimed : store.claimNext(BEHIND, 10)) {
            store.complete(claimed.seqId(), DeliveryOutcome.APPLIED, null);
        }
        await("the fault", () -> {
            for (QueuedBatch claimed : store.claimNext(BEHIND, 10)) {
                store.complete(claimed.seqId(), DeliveryOutcome.APPLIED, null);
            }
            return store.stats(BEHIND).spillFault() != null;
        });

        assertTrue(store.behindSpill(BEHIND));
        assertEquals(Rejection.BEHIND_SPILL, fromBehind(green(upsert("u2"))).rejection(), "snapshots keep being refused");
        store.purge(BEHIND);
        assertTrue(store.behindSpill(BEHIND), "only a restart of the controller clears the fault");
    }

    @Test
    void theClusterIsBehindItsSpillUntilTheLastBatchReadBackIsDelivered() {
        List<Long> seqIds = spillGreen();

        List<QueuedBatch> first = deliverGreen(4);
        assertEquals(seqIds.subList(0, 4), first.stream().map(QueuedBatch::seqId).toList());
        assertTrue(store.behindSpill(BEHIND), "the last batch is read back or still spilled");
        assertEquals(Rejection.BEHIND_SPILL, fromBehind(green(upsert("u1"))).rejection());

        deliverGreen(1);

        assertFalse(store.behindSpill(BEHIND));
        assertTrue(fromBehind(green(upsert("u2"), new SingleUsePut("k", 10L, null))).accepted(), "no longer refused");
        assertEquals(2, store.open(ClusterName.BLUE).getLast().batch().items().size());
    }

    @Test
    void aBatchReadBackKeepsTheClusterBehindWhileItWaitsInMemory() {
        spillGreen();
        for (QueuedBatch claimed : store.claimNext(BEHIND, 10)) {
            store.complete(claimed.seqId(), DeliveryOutcome.APPLIED, null);
        }
        await("the spill read back", () -> store.stats(BEHIND).spilledBatches() == 0);

        assertEquals(2, store.stats(BEHIND).pending(), "the batches read back wait in memory");
        assertTrue(store.behindSpill(BEHIND));
        assertEquals(Rejection.BEHIND_SPILL, fromBehind(green(upsert("u1"))).rejection());
    }

    private static List<String> logOf(Runnable action) {
        var lines = new CopyOnWriteArrayList<String>();
        var logger = java.util.logging.Logger.getLogger(InMemoryEventStore.class.getName());
        var handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                lines.add(record.getLevel() + " " + new SimpleFormatter().formatMessage(record));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(handler);
        try {
            action.run();
        } finally {
            logger.removeHandler(handler);
        }
        return lines;
    }

    @Test
    void everyForwardedUserDeleteLogsAnErrorWithItsBatchAndTheTrace() {
        spillGreen();
        Context traced = Span.wrap(SpanContext.create("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", TraceFlags.getSampled(), TraceState.getDefault()))
                .storeInContext(Context.root());
        SwitchyardBatch first = green(new UserDelete("victim1"));

        List<String> lines = logOf(() -> {
            store.store(first, 1, FROM_BEHIND, false, traced);
            store.store(green(new UserDelete("victim2")), 1, FROM_BEHIND, false);
            store.store(green(new UserDelete("victim3")), 1, FROM_BEHIND, false);
        });

        assertEquals(3, lines.size(), lines.toString());
        String line = lines.getFirst();
        assertTrue(line.startsWith("ERROR USER_DELETE forwarded from cluster GREEN"), line);
        assertTrue(line.contains(first.batchId().toString()) && line.contains("realm \"realm\"") && line.contains("\"victim1\"")
                && line.contains("trace 4bf92f3577b34da6a3ce929d0e0e4736"), line);
        assertFalse(lines.get(1).contains("trace"), lines.get(1));
    }

    @Test
    void aDeleteOfAClusterThatIsNotBehindItsSpillLogsNothing() {
        List<String> lines = logOf(() -> store.store(green(new UserDelete("u")), 1, FROM_BEHIND, false));

        assertEquals(List.of(), lines);
    }

}
