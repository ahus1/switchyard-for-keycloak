// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.SwitchyardBatch;

class InMemoryEventStoreTest {

    static final class TestClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T00:00:00Z");

        synchronized void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public synchronized Instant instant() {
            return now;
        }
    }

    final TestClock clock = new TestClock();
    final InMemoryEventStore store = new InMemoryEventStore(new InMemorySequencer(), clock);

    static SwitchyardBatch batch(ClusterName source, String... users) {
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), source, "realm", 0L,
                List.of(users), List.of());
    }

    static List<Long> ids(List<QueuedBatch> batches) {
        return batches.stream().map(QueuedBatch::seqId).toList();
    }

    @Test
    void sequencerIsStrictlyIncreasing() {
        Sequencer sequencer = new InMemorySequencer();
        long previous = sequencer.next();
        for (int i = 0; i < 100; i++) {
            long next = sequencer.next();
            assertTrue(next > previous);
            previous = next;
        }
    }

    @Test
    void concurrentStoresGetDistinctSeqIdsInStoreOrder() throws Exception {
        int threads = 8;
        int perThread = 200;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<List<Long>>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                String user = "u" + t;
                futures.add(pool.submit(() -> {
                    List<Long> mine = new ArrayList<>();
                    for (int i = 0; i < perThread; i++) {
                        mine.add(store.store(batch(ClusterName.OLD, user)));
                    }
                    return mine;
                }));
            }
            Set<Long> all = new HashSet<>();
            for (Future<List<Long>> future : futures) {
                List<Long> mine = future.get(30, TimeUnit.SECONDS);
                assertEquals(mine.stream().sorted().toList(), mine);
                all.addAll(mine);
            }
            assertEquals(threads * perThread, all.size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void storesForThePeerOfTheSource() {
        store.store(batch(ClusterName.OLD, "a"));
        assertEquals(1, store.stats(ClusterName.NEW).pending());
        assertEquals(0, store.stats(ClusterName.OLD).pending());
    }

    @Test
    void sameUserIsDeliveredOneAtATimeInSeqIdOrder() {
        long first = store.store(batch(ClusterName.OLD, "a"));
        long second = store.store(batch(ClusterName.OLD, "a"));

        assertEquals(List.of(first), ids(store.claimNext(ClusterName.NEW, 10)));
        assertTrue(store.claimNext(ClusterName.NEW, 10).isEmpty());
        assertTrue(store.claim(ClusterName.NEW, second).isEmpty());

        store.complete(first, DeliveryOutcome.APPLIED, null);
        assertEquals(List.of(second), ids(store.claimNext(ClusterName.NEW, 10)));
    }

    @Test
    void skippedEntryBlocksLaterEntriesOfItsUsersOnly() {
        long ab = store.store(batch(ClusterName.OLD, "a", "b"));
        long a = store.store(batch(ClusterName.OLD, "a"));
        long b = store.store(batch(ClusterName.OLD, "b"));
        long c = store.store(batch(ClusterName.OLD, "c"));
        long ac = store.store(batch(ClusterName.OLD, "a", "c"));

        assertEquals(List.of(ab, c), ids(store.claimNext(ClusterName.NEW, 10)));
        store.complete(c, DeliveryOutcome.APPLIED, null);
        assertTrue(store.claimNext(ClusterName.NEW, 10).isEmpty());
        assertTrue(store.claim(ClusterName.NEW, ac).isEmpty());

        store.complete(ab, DeliveryOutcome.APPLIED, null);
        assertEquals(List.of(a, b), ids(store.claimNext(ClusterName.NEW, 10)));
        assertTrue(store.claim(ClusterName.NEW, ac).isEmpty());
    }

    @Test
    void backedOffEntryBlocksItsUsersUntilTheBackoffElapses() {
        long a1 = store.store(batch(ClusterName.OLD, "a"));
        long a2 = store.store(batch(ClusterName.OLD, "a"));
        long b = store.store(batch(ClusterName.OLD, "b"));

        assertEquals(List.of(a1, b), ids(store.claimNext(ClusterName.NEW, 10)));
        store.release(a1, Duration.ofMillis(100), "boom");
        store.complete(b, DeliveryOutcome.APPLIED, null);
        long b2 = store.store(batch(ClusterName.OLD, "b"));

        assertEquals(List.of(b2), ids(store.claimNext(ClusterName.NEW, 10)));
        assertEquals("boom", store.stats(ClusterName.NEW).lastError());

        clock.advance(Duration.ofMillis(99));
        assertTrue(store.claim(ClusterName.NEW, a1).isEmpty());
        assertTrue(store.claim(ClusterName.NEW, a2).isEmpty());

        clock.advance(Duration.ofMillis(1));
        assertEquals(List.of(a1), ids(store.claimNext(ClusterName.NEW, 10)));
        assertTrue(store.claim(ClusterName.NEW, a2).isEmpty());
    }

    @Test
    void claimNextHonorsTheLimit() {
        long a = store.store(batch(ClusterName.OLD, "a"));
        long b = store.store(batch(ClusterName.OLD, "b"));
        long c = store.store(batch(ClusterName.OLD, "c"));

        assertEquals(List.of(a, b), ids(store.claimNext(ClusterName.NEW, 2)));
        assertEquals(List.of(c), ids(store.claimNext(ClusterName.NEW, 2)));
        assertEquals(new TargetStats(0, 3, 0, 0, java.util.OptionalLong.of(a), null), store.stats(ClusterName.NEW));
    }

    @Test
    void claimOfASpecificBatchIsExclusiveAndNeedsNoLowerPendingOfItsUsers() {
        long a = store.store(batch(ClusterName.OLD, "a"));
        long b = store.store(batch(ClusterName.OLD, "b"));

        assertTrue(store.claim(ClusterName.NEW, b).isPresent());
        assertTrue(store.claim(ClusterName.NEW, b).isEmpty());
        assertEquals(List.of(a), ids(store.claimNext(ClusterName.NEW, 10)));
        assertTrue(store.claim(ClusterName.OLD, a).isEmpty());
    }

    @Test
    void failedBatchIsKeptVisibleAndDeliveryContinues() {
        SwitchyardBatch rejected = batch(ClusterName.OLD, "a");
        long first = store.store(rejected);
        long second = store.store(batch(ClusterName.OLD, "a"));

        store.claimNext(ClusterName.NEW, 10);
        store.complete(first, DeliveryOutcome.FAILED, "unknown role");

        assertEquals(List.of(new FailedBatch(first, rejected.batchId(), "realm", ClusterName.OLD, "unknown role")),
                store.failed(ClusterName.NEW));
        assertEquals(List.of(second), ids(store.claimNext(ClusterName.NEW, 10)));
        store.complete(second, DeliveryOutcome.APPLIED, null);
        TargetStats stats = store.stats(ClusterName.NEW);
        assertEquals(1, stats.failed());
        assertEquals(1, stats.delivered());
        assertEquals(0, stats.pending() + stats.inFlight());
        assertTrue(stats.oldestPendingSeqId().isEmpty());
    }

    @Test
    void completeAndReleaseRequireAClaim() {
        long seqId = store.store(batch(ClusterName.OLD, "a"));
        assertThrows(IllegalStateException.class, () -> store.complete(seqId, DeliveryOutcome.APPLIED, null));
        assertThrows(IllegalStateException.class, () -> store.release(seqId, Duration.ZERO, "x"));
        assertThrows(IllegalStateException.class, () -> store.complete(seqId + 1, DeliveryOutcome.APPLIED, null));
        store.claimNext(ClusterName.NEW, 1);
        assertThrows(IllegalArgumentException.class, () -> store.complete(seqId, DeliveryOutcome.QUEUED, null));
    }

    @Test
    void targetsAreIndependent() {
        long toNew = store.store(batch(ClusterName.OLD, "a"));
        long toOld = store.store(batch(ClusterName.NEW, "a"));

        assertEquals(List.of(toNew), ids(store.claimNext(ClusterName.NEW, 10)));
        assertEquals(List.of(toOld), ids(store.claimNext(ClusterName.OLD, 10)));

        store.release(toNew, Duration.ofSeconds(10), "down");
        assertEquals(1, store.stats(ClusterName.NEW).pending());
        assertEquals(1, store.stats(ClusterName.OLD).inFlight());
        store.complete(toOld, DeliveryOutcome.APPLIED, null);
        assertEquals(1, store.stats(ClusterName.OLD).delivered());
        assertEquals(0, store.stats(ClusterName.NEW).delivered());
        assertEquals(null, store.stats(ClusterName.OLD).lastError());
    }

    @Test
    void disjointUsersAreClaimedConcurrentlyAndNeverTheSameBatchTwice() throws Exception {
        int users = 50;
        int perUser = 20;
        for (int i = 0; i < perUser; i++) {
            for (int u = 0; u < users; u++) {
                store.store(batch(ClusterName.OLD, "u" + u));
            }
        }
        int workers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CountDownLatch start = new CountDownLatch(1);
        List<Long> deliveryOrder = Collections.synchronizedList(new ArrayList<>());
        Set<String> inFlightUsers = Collections.synchronizedSet(new HashSet<>());
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int w = 0; w < workers; w++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    while (deliveryOrder.size() < users * perUser) {
                        for (QueuedBatch claimed : store.claimNext(ClusterName.NEW, 3)) {
                            String user = claimed.batch().userIds().get(0);
                            assertTrue(inFlightUsers.add(user), "user delivered concurrently: " + user);
                            deliveryOrder.add(claimed.seqId());
                            inFlightUsers.remove(user);
                            store.complete(claimed.seqId(), DeliveryOutcome.APPLIED, null);
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(users * perUser, new HashSet<>(deliveryOrder).size());
        for (int u = 0; u < users; u++) {
            long user = u;
            List<Long> mine = deliveryOrder.stream().filter(id -> (id - 1) % users == user).toList();
            assertEquals(mine.stream().sorted().toList(), mine);
        }
        assertEquals(users * perUser, store.stats(ClusterName.NEW).delivered());
    }

    @Test
    void modeChangesOnlyByCompareAndSet() {
        ModeStore modes = new InMemoryModeStore(Mode.OLD);
        assertEquals(Mode.OLD, modes.current());

        assertFalse(modes.compareAndSet(Mode.NEW, Mode.DRAINING_TO_OLD));
        assertEquals(Mode.OLD, modes.current());

        assertTrue(modes.compareAndSet(Mode.OLD, Mode.DRAINING_TO_NEW));
        assertFalse(modes.compareAndSet(Mode.OLD, Mode.DRAINING_TO_NEW));
        assertEquals(Mode.DRAINING_TO_NEW, modes.current());
    }
}
