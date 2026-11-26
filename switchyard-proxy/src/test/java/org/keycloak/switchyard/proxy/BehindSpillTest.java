// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.proxy.InMemoryEventStoreTest.batch;
import static org.keycloak.switchyard.proxy.InMemoryEventStoreTest.federatedUpsert;
import static org.keycloak.switchyard.proxy.InMemoryEventStoreTest.itemBatch;
import static org.keycloak.switchyard.proxy.InMemoryEventStoreTest.items;
import static org.keycloak.switchyard.proxy.InMemoryEventStoreTest.sync;
import static org.keycloak.switchyard.proxy.InMemoryEventStoreTest.upsert;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.SimpleFormatter;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.GrantRevoke;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SingleUseKeys;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.common.SingleUseRemove;
import org.keycloak.switchyard.common.StoredEvent;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.TokenRevoke;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserLogout;
import org.keycloak.switchyard.common.UserSessions;
import org.keycloak.switchyard.proxy.SwitchyardEventStore.BehindAction;
import org.keycloak.switchyard.proxy.SwitchyardEventStore.Limits;
import org.keycloak.switchyard.proxy.SwitchyardEventStore.Rejection;
import org.keycloak.switchyard.proxy.SwitchyardEventStore.ParkedKey;
import org.keycloak.switchyard.proxy.SwitchyardEventStore.Stored;

/**
 * A cluster behind its spill, as GREEN while BLUE is served: the queue for GREEN spills, and what GREEN writes meanwhile is split, parked, dropped and echoed
 * (R-PRX-82 … R-PRX-85, R-LOG-9, R-MET-10, D-226).
 */
class BehindSpillTest {

    private static final ClusterName BEHIND = ClusterName.GREEN;
    private static final Limits THREE = new Limits(300, 100_000, true);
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

    @FunctionalInterface
    private interface Check {
        boolean holds() throws Exception;
    }

    private static void await(String what, Check condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.holds()) {
            assertTrue(System.nanoTime() < deadline, "timed out waiting for " + what);
            Thread.sleep(2);
        }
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
    private List<QueuedBatch> deliverGreen(int expected) throws Exception {
        List<QueuedBatch> delivered = new ArrayList<>();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (delivered.size() < expected) {
            assertTrue(System.nanoTime() < deadline, "timed out, delivered " + delivered.stream().map(QueuedBatch::seqId).toList());
            for (QueuedBatch claimed : store.claimNext(BEHIND, expected - delivered.size())) {
                delivered.add(claimed);
                store.complete(claimed.seqId(), DeliveryOutcome.APPLIED, null);
            }
            Thread.sleep(1);
        }
        return delivered;
    }

    private long generation;

    private List<ParkedKey> readKeys(int count) throws Exception {
        List<ParkedKey> keys = new ArrayList<>();
        await(count + " parked keys written", () -> {
            var read = store.readParkedKeys(BEHIND, count - keys.size());
            generation = read.generation();
            keys.addAll(read.keys());
            return keys.size() == count;
        });
        return keys;
    }

    private List<String> files() throws IOException {
        try (Stream<Path> list = Files.list(dir)) {
            return list.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("keys-")).sorted().toList();
        }
    }

    private long behind(TargetStats stats, String type, BehindAction action) {
        return stats.behindSpillItems().getOrDefault(new TargetStats.ItemAction(type, action), 0L);
    }

    @Test
    void parksSnapshotsDropsSingleUsePutsForwardsTheRestAndEchoesTheTerminalItems() throws Exception {
        spillGreen();
        SwitchyardBatch incoming = green(upsert("u1"), federatedUpsert("u2"), new UserSessions("u3", List.of("s3"), List.of()), sync("s4", "u4", false),
                new SingleUsePut("k1", 10L, null), new SessionLogout("s5", "u5"), new UserLogout("u6"), new GrantRevoke("u7", "c", true), new TokenRevoke("t", 10L),
                new SingleUseRemove("k2"), new UserDelete("u8"), new StoredEvent(new StoredEvent.Event("e1", 1L, "LOGIN", "realm", null, "u9", null, null, null, null)));

        Stored stored = fromBehind(incoming);

        assertTrue(stored.accepted());
        List<SwitchyardItem> forwarded = store.open(ClusterName.BLUE).getFirst().batch().items();
        assertEquals(List.of("SESSION_LOGOUT", "USER_LOGOUT", "GRANT_REVOKE", "TOKEN_REVOKE", "SINGLE_USE_REMOVE", "USER_DELETE", "STORED_EVENT"), types(forwarded));
        assertEquals(List.of(new ParkedKey("realm", "u1", null), new ParkedKey("realm", "u2", null), new ParkedKey("realm", "u3", null),
                new ParkedKey("realm", "u4", "s4")), readKeys(4));

        List<QueuedBatch> inGreen = deliverGreen(6);
        QueuedBatch echo = inGreen.getLast();
        assertEquals(ClusterName.BLUE, echo.batch().sourceCluster());
        assertEquals(List.of("SESSION_LOGOUT", "USER_LOGOUT", "GRANT_REVOKE", "SINGLE_USE_REMOVE", "USER_DELETE"), types(echo.batch().items()), "never a token revoke");

        TargetStats stats = store.stats(BEHIND);
        assertEquals(4, stats.parkedKeys());
        assertEquals(5, stats.echoedLogouts());
        for (String type : List.of("USER_UPSERT", "FEDERATED_USER_UPSERT", "USER_SESSIONS", "SESSION_SYNC")) {
            assertEquals(1, behind(stats, type, BehindAction.PARKED), type);
        }
        assertEquals(1, behind(stats, "SINGLE_USE_PUT", BehindAction.DROPPED));
        for (String type : List.of("SESSION_LOGOUT", "USER_LOGOUT", "GRANT_REVOKE", "SINGLE_USE_REMOVE", "USER_DELETE")) {
            assertEquals(1, behind(stats, type, BehindAction.ECHOED), type);
            assertEquals(1, behind(stats, type, BehindAction.FORWARDED), type);
        }
        assertEquals(1, behind(stats, "TOKEN_REVOKE", BehindAction.FORWARDED));
        assertEquals(0, behind(stats, "TOKEN_REVOKE", BehindAction.ECHOED));
        assertEquals(1, behind(stats, "STORED_EVENT", BehindAction.FORWARDED));
        assertEquals(0, behind(stats, "USER_UPSERT", BehindAction.FORWARDED));
    }

    @Test
    void theBatchKeepsOnlyTheSingleUseKeysOfItsRemainingItems() {
        spillGreen();
        SwitchyardItem put = items(new SingleUsePut("k1", 10L, null)).getFirst();
        SwitchyardItem remove = items(new SingleUseRemove("k2")).getFirst();
        SwitchyardBatch incoming = new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.GREEN, "26.6.4", "0123456789abcdef", "realm",
                0L, List.of(), List.of(), List.of(SingleUseKeys.hash("k1"), SingleUseKeys.hash("k2")), List.of(put, remove), null, null);

        fromBehind(incoming);

        assertEquals(List.of(SingleUseKeys.hash("k2")), store.open(ClusterName.BLUE).getFirst().batch().singleUseKeys());
        assertEquals(List.of("SINGLE_USE_REMOVE"), types(store.open(ClusterName.BLUE).getFirst().batch().items()));
    }

    @Test
    void aClusterThatIsNotBehindItsSpillOrIsServedIsNotSplit() {
        SwitchyardBatch incoming = green(upsert("u1"), new SingleUsePut("k", 10L, null), new UserLogout("u1"));
        assertTrue(fromBehind(incoming).accepted(), "not behind: its queue holds nothing spilled");
        assertEquals(3, store.open(ClusterName.BLUE).getFirst().batch().items().size());
        assertFalse(store.behindSpill(BEHIND));

        spillGreen();
        assertTrue(store.store(incoming, 1, FROM_SERVED, false).accepted());
        assertEquals(3, store.open(ClusterName.BLUE).get(1).batch().items().size(), "the proxy routes traffic to it");
        assertEquals(0, store.stats(BEHIND).parkedKeys());
    }

    @Test
    void theEchoIsQueuedBehindTheSpilledBatchesOfItsSourceCluster() throws Exception {
        List<Long> spilled = spillGreen();

        fromBehind(green(new SessionLogout("s1", "u1")));

        List<QueuedBatch> inGreen = deliverGreen(6);
        assertEquals(spilled, inGreen.subList(0, 5).stream().map(QueuedBatch::seqId).toList());
        assertTrue(inGreen.getLast().seqId() > spilled.getLast());
        assertEquals(List.of("SESSION_LOGOUT"), types(inGreen.getLast().batch().items()));
        assertEquals(1, store.open(ClusterName.BLUE).size(), "and the logout is forwarded to BLUE as well");
    }

    @Test
    void aBatchWithOnlySnapshotsOrSingleUsePutsIsParkedAndTakesNoSeqId() throws Exception {
        List<Long> spilled = spillGreen();

        Stored parked = fromBehind(green(upsert("u1"), sync("s1", "u1", false)));
        Stored dropped = fromBehind(green(new SingleUsePut("k", 10L, null)));
        Stored mixed = fromBehind(green(new SingleUsePut("k", 10L, null), upsert("u2")));

        assertTrue(parked.parked());
        assertTrue(dropped.parked());
        assertTrue(mixed.parked());
        assertFalse(parked.accepted());
        assertEquals(spilled.getLast() + 1, store.store(batch(ClusterName.BLUE, "next"), 100, THREE, false).seqIdOrThrow(), "no seqId was taken");
        assertEquals(0, store.stats(ClusterName.BLUE).pending());
        assertEquals(0, store.stats(ClusterName.BLUE).rejected());
        assertEquals(3, readKeys(3).size());
    }

    // R-PRX-37
    @Test
    void aPurgeDropsTheParkedKeysAndDeletesTheKeyFile() throws Exception {
        spillGreen();
        fromBehind(green(upsert("u1"), sync("s1", "u1", false)));
        await("the key file", () -> store.stats(BEHIND).keyBytes() > 0);
        long generation = store.parkedKeysGeneration(BEHIND);
        assertEquals(2, store.spillReport(BEHIND).orElseThrow().parkedKeys());

        var purged = store.purge(BEHIND);

        assertEquals(2, purged.parkedKeys());
        assertEquals(0, store.stats(BEHIND).parkedKeys());
        assertEquals(0, store.stats(BEHIND).keyBytes());
        assertTrue(store.parkedKeysGeneration(BEHIND) > generation, "a reader of the old keys sees that they are gone");
        assertTrue(store.readParkedKeys(BEHIND, 10).keys().isEmpty());
        await("the files deleted", () -> {
            try (var list = java.nio.file.Files.list(dir)) {
                return list.findAny().isEmpty();
            }
        });
        assertTrue(store.spillReport(BEHIND).isEmpty());
    }

    @Test
    void anEmptyBatchIsQueuedAsBefore() {
        spillGreen();
        assertTrue(fromBehind(green()).accepted());
    }

    @Test
    void aParkedBatchNeedsNoRoomInTheTargetsQueue() {
        spillGreen();
        Limits full = new Limits(0, 0, false, true);
        assertTrue(store.store(green(upsert("u1")), 1, full, false).parked());
        assertEquals(SwitchyardEventStore.Rejection.QUEUE_FULL, store.store(green(upsert("u2"), new UserLogout("u1")), 1, full, false).rejection());
        assertEquals(1, store.stats(BEHIND).parkedKeys(), "a refused batch parks nothing");
    }

    @Test
    void theKeyFileIsReadBackInOrderAndDeletedOnceEveryKeyIsAnswered() throws Exception {
        spillGreen();
        List<ParkedKey> parked = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            fromBehind(green(upsert("u" + i)));
            parked.add(new ParkedKey("realm", "u" + i, null));
        }
        assertEquals(30, store.stats(BEHIND).parkedKeys());

        List<ParkedKey> first = readKeys(10);
        List<ParkedKey> rest = readKeys(20);

        assertEquals(parked.subList(0, 10), first);
        assertEquals(parked.subList(10, 30), rest);
        assertEquals(List.of("keys-GREEN.dat"), files());
        assertTrue(store.stats(BEHIND).keyBytes() > 0);
        store.answeredParkedKeys(BEHIND, generation, 10);
        assertEquals(List.of("keys-GREEN.dat"), files(), "keys remain");
        store.answeredParkedKeys(BEHIND, generation, 20);
        await("the key file deleted", () -> files().isEmpty());
        assertEquals(0, store.stats(BEHIND).parkedKeys());
        assertEquals(0, store.stats(BEHIND).keyBytes());

        fromBehind(green(upsert("again")));
        assertEquals(List.of(new ParkedKey("realm", "again", null)), readKeys(1), "a new key file starts");
    }

    @Test
    void theKeyFileCountsTowardsTheMaximumTogetherWithTheSpill() throws Exception {
        spillGreen();
        fromBehind(green(upsert("u1")));
        await("the key written", () -> store.stats(BEHIND).keyBytes() > 0);
        TargetStats stats = store.stats(BEHIND);
        long counted = stats.openBytes();
        assertEquals(stats.memoryBytes() + stats.spilledBytes() + stats.spilledBatches() * SpillCipher.OVERHEAD + stats.keyBytes(), counted);
        long needed = counted + 100 + SpillCipher.OVERHEAD;

        assertEquals(SwitchyardEventStore.Rejection.QUEUE_FULL,
                store.store(batch(ClusterName.BLUE, "x"), 100, new Limits(300, needed - 1, true), false).rejection());
        assertTrue(store.store(batch(ClusterName.BLUE, "x"), 100, new Limits(300, needed, true), false).accepted());
    }

    @Test
    void aKeyWhoseWriteFailsIsLostAndTheBatchIsStillAnswered() throws Exception {
        spillGreen();
        store.channelWrite = (channel, buffer, position) -> {
            throw new IOException("No space left on device");
        };

        Stored stored = fromBehind(green(upsert("u1"), new UserLogout("u2")));

        assertTrue(stored.accepted(), "the answer does not wait for the keys");
        await("the key lost", () -> store.stats(BEHIND).lostKeys() == 1);
        assertEquals(0, store.stats(BEHIND).parkedKeys());
        assertEquals(List.of(), store.readParkedKeys(BEHIND, 10).keys());
    }

    @Test
    void aKeyThatFindsTheWritersQueueFullIsLost() throws Exception {
        var release = new CountDownLatch(1);
        store.channelWrite = (channel, buffer, position) -> {
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            return channel.write(buffer, position);
        };
        store.maxHandoffs = 2;
        for (int i = 0; i < 3; i++) {
            assertTrue(store.store(batch(ClusterName.BLUE, "b" + i), 100, new Limits(100, 100_000, true), false).accepted());
        }

        assertTrue(fromBehind(green(upsert("u1"))).parked());

        assertEquals(1, store.stats(BEHIND).lostKeys());
        assertEquals(0, store.stats(BEHIND).parkedKeys());
        release.countDown();
        assertEquals(List.of(), store.readParkedKeys(BEHIND, 10).keys());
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
    void anEchoIntoASpillingSourceWhoseWriterIsAtItsBoundRefusesTheBatchWithoutChangingAnything() throws Exception {
        var gate = new Gate();
        gate.release = new CountDownLatch(1);
        store.maxHandoffs = 2;
        try {
            for (int i = 0; i < 5; i++) {
                assertTrue(store.store(batch(ClusterName.BLUE, "b" + i), 100, THREE, false).accepted());
            }
            int open = store.open(ClusterName.BLUE).size();

            Stored refused = fromBehind(green(upsert("u1"), new SessionLogout("s1", "u1")));

            assertEquals(Rejection.WRITER_BEHIND, refused.rejection());
            assertEquals(0, store.stats(BEHIND).parkedKeys());
            assertEquals(open, store.open(ClusterName.BLUE).size());
            assertTrue(fromBehind(green(upsert("u2"))).parked(), "nothing to echo, so the batch needs no hand-off");

            for (int i = 0; i < 5; i++) {
                assertTrue(store.store(itemBatch(ClusterName.GREEN, new SessionLogout("g" + i, "u")), 100, THREE, false).accepted());
            }
            Limits roomy = new Limits(1_000_000, 1_000_000, true);
            assertEquals(Rejection.WRITER_BEHIND, store.store(itemBatch(ClusterName.BLUE, new SessionLogout("s2", "u")), 1, roomy, true).rejection(),
                    "the draining echo has no room either");
        } finally {
            gate.release.countDown();
        }
    }

    @Test
    void anAnswerForALostKeyFileDoesNotCountAgainstTheNewOne() throws Exception {
        spillGreen();
        fromBehind(green(upsert("u0")));
        await("the first key written", () -> store.stats(BEHIND).keyBytes() > 0);
        long old = store.readParkedKeys(BEHIND, 0).generation();
        corrupt(dir.resolve("keys-GREEN.dat"));
        fromBehind(green(upsert("u1")));
        assertEquals(List.of(), store.readParkedKeys(BEHIND, 10).keys());
        long lost = store.readParkedKeys(BEHIND, 0).generation();
        assertTrue(lost != old, "the lost file has its generation retired");
        fromBehind(green(upsert("k1")));
        fromBehind(green(upsert("k2")));
        assertEquals(2, store.stats(BEHIND).parkedKeys());

        store.answeredParkedKeys(BEHIND, old, 2);

        assertEquals(2, store.stats(BEHIND).parkedKeys());
        assertEquals(lost, store.readParkedKeys(BEHIND, 0).generation());
        assertEquals(List.of(new ParkedKey("realm", "k1", null), new ParkedKey("realm", "k2", null)), readKeys(2));
        assertEquals(lost, generation);
    }

    @Test
    void retiredKeyWritesDoNotRecreateTheFileAndNewKeysLandInAFreshOne() throws Exception {
        spillGreen();
        var gate = new Gate();
        fromBehind(green(upsert("u0")));
        await("the first key written", () -> store.stats(BEHIND).keyBytes() > 0);
        corrupt(dir.resolve("keys-GREEN.dat"));
        gate.release = new CountDownLatch(1);
        fromBehind(green(upsert("k1")));
        fromBehind(green(upsert("k2")));

        assertEquals(List.of(), store.readParkedKeys(BEHIND, 10).keys());
        assertEquals(3, store.stats(BEHIND).lostKeys());
        fromBehind(green(upsert("k3")));
        gate.release.countDown();

        assertEquals(List.of(new ParkedKey("realm", "k3", null)), readKeys(1));
        assertEquals(1, store.stats(BEHIND).parkedKeys());
        assertEquals(3, store.stats(BEHIND).lostKeys());
        assertEquals(List.of("keys-GREEN.dat"), files());
    }

    @Test
    void aLostSpillKeepsTheClusterBehindItsSpillUntilItIsCleared() throws Exception {
        spillGreen();
        fromBehind(green(upsert("u1")));
        Path segment = dir.resolve("spill-GREEN-0.seg");
        await("the records written", () -> Files.exists(segment) && Files.size(segment) > 100);
        corrupt(segment);

        for (QueuedBatch claimed : store.claimNext(BEHIND, 10)) {
            store.complete(claimed.seqId(), DeliveryOutcome.APPLIED, null);
        }
        await("the loss", () -> store.stats(BEHIND).lostBatches() > 0);
        await("the memory delivered", () -> store.stats(BEHIND).pending() == 0 || !store.claimNext(BEHIND, 10).isEmpty());
        for (QueuedBatch claimed : store.claimNext(BEHIND, 10)) {
            store.complete(claimed.seqId(), DeliveryOutcome.APPLIED, null);
        }

        assertTrue(store.behindSpill(BEHIND));
        assertTrue(fromBehind(green(upsert("u2"))).parked(), "snapshots keep being parked");
        store.clearLostSpill(BEHIND);
        assertFalse(store.behindSpill(BEHIND));
    }

    @Test
    void aFailedLastKeyWriteRetiresTheKeyFileAfterEarlierKeysAreAnswered() throws Exception {
        spillGreen();
        var gate = new Gate();
        fromBehind(green(upsert("k1")));
        await("the first key written", () -> store.stats(BEHIND).keyBytes() > 0);
        gate.release = new CountDownLatch(1);
        gate.fail = true;
        fromBehind(green(upsert("k2")));

        store.answeredParkedKeys(BEHIND, generation, 1);
        assertEquals(1, store.stats(BEHIND).parkedKeys());
        gate.release.countDown();

        await("the file retired", () -> files().isEmpty());
        assertEquals(0, store.stats(BEHIND).parkedKeys());
        assertEquals(0, store.stats(BEHIND).keyBytes());
        assertEquals(1, store.stats(BEHIND).lostKeys());
    }

    @Test
    void theClusterIsBehindItsSpillUntilTheLastBatchReadBackIsDelivered() throws Exception {
        List<Long> seqIds = spillGreen();

        List<QueuedBatch> first = deliverGreen(4);
        assertEquals(seqIds.subList(0, 4), first.stream().map(QueuedBatch::seqId).toList());
        assertTrue(store.behindSpill(BEHIND), "the last batch is read back or still spilled");
        assertTrue(fromBehind(green(upsert("u1"))).parked());

        deliverGreen(1);

        assertFalse(store.behindSpill(BEHIND));
        assertTrue(fromBehind(green(upsert("u2"), new SingleUsePut("k", 10L, null))).accepted(), "no longer split");
        assertEquals(2, store.open(ClusterName.BLUE).getLast().batch().items().size());
        assertEquals(1, store.stats(BEHIND).parkedKeys());
    }

    @Test
    void aBatchReadBackKeepsTheClusterBehindWhileItWaitsInMemory() throws Exception {
        spillGreen();
        for (QueuedBatch claimed : store.claimNext(BEHIND, 10)) {
            store.complete(claimed.seqId(), DeliveryOutcome.APPLIED, null);
        }
        await("the spill read back", () -> store.stats(BEHIND).spilledBatches() == 0);

        assertEquals(2, store.stats(BEHIND).pending(), "the batches read back wait in memory");
        assertTrue(store.behindSpill(BEHIND));
        assertTrue(fromBehind(green(upsert("u1"))).parked());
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
    void everyForwardedUserDeleteLogsAWarnWithItsBatchAndTheTrace() {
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
        assertTrue(line.startsWith("WARN USER_DELETE forwarded from cluster GREEN"), line);
        assertTrue(line.contains(first.batchId().toString()) && line.contains("realm \"realm\"") && line.contains("\"victim1\"")
                && line.contains("trace 4bf92f3577b34da6a3ce929d0e0e4736"), line);
        assertFalse(lines.get(1).contains("trace"), lines.get(1));
    }

    @Test
    void aDeleteOfAClusterThatIsNotBehindItsSpillLogsNothing() {
        List<String> lines = logOf(() -> store.store(green(new UserDelete("u")), 1, FROM_BEHIND, false));

        assertEquals(List.of(), lines);
    }

    @Test
    void droppedSingleUsePutsLogAFewLinesPerMinuteAndThenTheNumberNotLogged() {
        spillGreen();

        List<String> lines = logOf(() -> {
            for (int i = 0; i < 5; i++) {
                fromBehind(green(new SingleUsePut("k" + i, 10L, null)));
            }
        });

        assertEquals(1, lines.size(), lines.toString());
        assertTrue(lines.getFirst().startsWith("WARN SINGLE_USE_PUT dropped from cluster GREEN"), lines.getFirst());
        assertFalse(lines.getFirst().contains("not logged"));
        assertEquals(List.of(), logOf(() -> fromBehind(green(new SingleUsePut("k", 10L, null)))), "within the interval");

        clock.advance(Duration.ofSeconds(20));
        List<String> later = logOf(() -> fromBehind(green(new SingleUsePut("k", 10L, null))));

        assertEquals(1, later.size(), later.toString());
        assertTrue(later.getFirst().contains("5 more since the last line not logged"), later.getFirst());
        assertEquals(7, store.stats(BEHIND).behindSpillItems().get(new TargetStats.ItemAction("SINGLE_USE_PUT", BehindAction.DROPPED)));
    }
}
