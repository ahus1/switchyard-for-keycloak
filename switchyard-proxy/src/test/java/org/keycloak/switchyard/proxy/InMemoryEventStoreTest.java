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
                List.of(users), List.of(), List.of(), null);
    }

    static SwitchyardBatch sessionBatch(String user, String... sessions) {
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "realm", 0L,
                List.of(user), List.of(sessions), List.of(), null);
    }

    static SwitchyardBatch keyBatch(String user, String... hashes) {
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "realm", 0L,
                List.of(user), List.of(), List.of(hashes), List.of(), null, null);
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
                        mine.add(store.store(batch(ClusterName.BLUE, user)));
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
    void rejectsBatchesOnceTheOpenBatchesReachTheLimitAndAcceptsAgainWhenOneCompletes() {
        long first = store.store(batch(ClusterName.BLUE, "a"), 60, 100).orElseThrow();
        store.store(batch(ClusterName.BLUE, "b"), 60, 100).orElseThrow();
        assertTrue(store.store(batch(ClusterName.BLUE, "c"), 60, 100).isEmpty());
        assertTrue(store.store(batch(ClusterName.GREEN, "d"), 60, 100).isPresent(), "each target has its own limit");
        assertEquals(1, store.stats(ClusterName.GREEN).rejected());
        assertEquals(2, store.stats(ClusterName.GREEN).pending());

        store.claim(ClusterName.GREEN, first).orElseThrow();
        store.complete(first, DeliveryOutcome.APPLIED, null);
        assertTrue(store.store(batch(ClusterName.BLUE, "c"), 60, 100).isPresent());
    }

    @Test
    void storesForThePeerOfTheSource() {
        store.store(batch(ClusterName.BLUE, "a"));
        assertEquals(1, store.stats(ClusterName.GREEN).pending());
        assertEquals(0, store.stats(ClusterName.BLUE).pending());
    }

    @Test
    void sameUserIsDeliveredOneAtATimeInSeqIdOrder() {
        long first = store.store(batch(ClusterName.BLUE, "a"));
        long second = store.store(batch(ClusterName.BLUE, "a"));

        assertEquals(List.of(first), ids(store.claimNext(ClusterName.GREEN, 10)));
        assertTrue(store.claimNext(ClusterName.GREEN, 10).isEmpty());
        assertTrue(store.claim(ClusterName.GREEN, second).isEmpty());

        store.complete(first, DeliveryOutcome.APPLIED, null);
        assertEquals(List.of(second), ids(store.claimNext(ClusterName.GREEN, 10)));
    }

    @Test
    void batchesThatShareOnlyASessionAreDeliveredOneAtATime() {
        long first = store.store(sessionBatch("a", "s1"));
        long second = store.store(sessionBatch("b", "s1"));
        long other = store.store(sessionBatch("c", "s2"));

        assertEquals(List.of(first, other), ids(store.claimNext(ClusterName.GREEN, 10)));
        assertTrue(store.claim(ClusterName.GREEN, second).isEmpty());

        store.complete(first, DeliveryOutcome.APPLIED, null);
        assertEquals(List.of(second), ids(store.claimNext(ClusterName.GREEN, 10)));
    }

    @Test
    void batchesThatShareOnlyASingleUseKeyAreDeliveredOneAtATime() {
        long first = store.store(keyBatch("a", "h1"));
        long second = store.store(keyBatch("b", "h1", "h2"));
        long other = store.store(keyBatch("c", "h3"));

        assertEquals(List.of(first, other), ids(store.claimNext(ClusterName.GREEN, 10)));
        assertTrue(store.claim(ClusterName.GREEN, second).isEmpty());

        store.complete(first, DeliveryOutcome.APPLIED, null);
        assertEquals(List.of(second), ids(store.claimNext(ClusterName.GREEN, 10)));
    }

    @Test
    void singleUseKeysDoNotCollideWithUserOrSessionKeys() {
        long user = store.store(sessionBatch("x"));
        long session = store.store(sessionBatch("y", "x"));
        long key = store.store(keyBatch("z", "x"));

        assertEquals(List.of(user, session, key), ids(store.claimNext(ClusterName.GREEN, 10)));
    }

    @Test
    void userAndSessionKeysDoNotCollide() {
        long user = store.store(sessionBatch("x"));
        long session = store.store(sessionBatch("y", "x"));
        long noSessions = store.store(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE,
                "realm", 0L, List.of("z"), null, List.of(), null));

        assertEquals(List.of(user, session, noSessions), ids(store.claimNext(ClusterName.GREEN, 10)));
    }

    @Test
    void skippedEntryBlocksLaterEntriesOfItsUsersOnly() {
        long ab = store.store(batch(ClusterName.BLUE, "a", "b"));
        long a = store.store(batch(ClusterName.BLUE, "a"));
        long b = store.store(batch(ClusterName.BLUE, "b"));
        long c = store.store(batch(ClusterName.BLUE, "c"));
        long ac = store.store(batch(ClusterName.BLUE, "a", "c"));

        assertEquals(List.of(ab, c), ids(store.claimNext(ClusterName.GREEN, 10)));
        store.complete(c, DeliveryOutcome.APPLIED, null);
        assertTrue(store.claimNext(ClusterName.GREEN, 10).isEmpty());
        assertTrue(store.claim(ClusterName.GREEN, ac).isEmpty());

        store.complete(ab, DeliveryOutcome.APPLIED, null);
        assertEquals(List.of(a, b), ids(store.claimNext(ClusterName.GREEN, 10)));
        assertTrue(store.claim(ClusterName.GREEN, ac).isEmpty());
    }

    @Test
    void backedOffEntryBlocksItsUsersUntilTheBackoffElapses() {
        long a1 = store.store(batch(ClusterName.BLUE, "a"));
        long a2 = store.store(batch(ClusterName.BLUE, "a"));
        long b = store.store(batch(ClusterName.BLUE, "b"));

        assertEquals(List.of(a1, b), ids(store.claimNext(ClusterName.GREEN, 10)));
        store.release(a1, Duration.ofMillis(100), "boom");
        store.complete(b, DeliveryOutcome.APPLIED, null);
        long b2 = store.store(batch(ClusterName.BLUE, "b"));

        assertEquals(List.of(b2), ids(store.claimNext(ClusterName.GREEN, 10)));
        assertEquals("boom", store.stats(ClusterName.GREEN).lastError());

        clock.advance(Duration.ofMillis(99));
        assertTrue(store.claim(ClusterName.GREEN, a1).isEmpty());
        assertTrue(store.claim(ClusterName.GREEN, a2).isEmpty());

        clock.advance(Duration.ofMillis(1));
        assertEquals(List.of(a1), ids(store.claimNext(ClusterName.GREEN, 10)));
        assertTrue(store.claim(ClusterName.GREEN, a2).isEmpty());
    }

    @Test
    void claimNextHonorsTheLimit() {
        long a = store.store(batch(ClusterName.BLUE, "a"));
        long b = store.store(batch(ClusterName.BLUE, "b"));
        long c = store.store(batch(ClusterName.BLUE, "c"));

        assertEquals(List.of(a, b), ids(store.claimNext(ClusterName.GREEN, 2)));
        assertEquals(List.of(c), ids(store.claimNext(ClusterName.GREEN, 2)));
        assertEquals(new TargetStats(0, 3, 0, 0, 0, java.util.OptionalLong.of(a), null), store.stats(ClusterName.GREEN));
    }

    @Test
    void claimOfASpecificBatchIsExclusiveAndNeedsNoLowerPendingOfItsUsers() {
        long a = store.store(batch(ClusterName.BLUE, "a"));
        long b = store.store(batch(ClusterName.BLUE, "b"));

        assertTrue(store.claim(ClusterName.GREEN, b).isPresent());
        assertTrue(store.claim(ClusterName.GREEN, b).isEmpty());
        assertEquals(List.of(a), ids(store.claimNext(ClusterName.GREEN, 10)));
        assertTrue(store.claim(ClusterName.BLUE, a).isEmpty());
    }

    @Test
    void failedBatchIsKeptVisibleAndDeliveryContinues() {
        SwitchyardBatch rejected = batch(ClusterName.BLUE, "a");
        long first = store.store(rejected);
        long second = store.store(batch(ClusterName.BLUE, "a"));

        store.claimNext(ClusterName.GREEN, 10);
        store.complete(first, DeliveryOutcome.FAILED, "unknown role");

        assertEquals(List.of(new FailedBatch(first, rejected.batchId(), "realm", ClusterName.BLUE, "unknown role")),
                store.failed(ClusterName.GREEN));
        assertEquals(List.of(second), ids(store.claimNext(ClusterName.GREEN, 10)));
        store.complete(second, DeliveryOutcome.APPLIED, null);
        TargetStats stats = store.stats(ClusterName.GREEN);
        assertEquals(1, stats.failed());
        assertEquals(1, stats.delivered());
        assertEquals(0, stats.pending() + stats.inFlight());
        assertTrue(stats.oldestPendingSeqId().isEmpty());
    }

    @Test
    void completeAndReleaseRequireAClaim() {
        long seqId = store.store(batch(ClusterName.BLUE, "a"));
        assertThrows(IllegalStateException.class, () -> store.complete(seqId, DeliveryOutcome.APPLIED, null));
        assertThrows(IllegalStateException.class, () -> store.release(seqId, Duration.ZERO, "x"));
        assertThrows(IllegalStateException.class, () -> store.complete(seqId + 1, DeliveryOutcome.APPLIED, null));
        store.claimNext(ClusterName.GREEN, 1);
        assertThrows(IllegalArgumentException.class, () -> store.complete(seqId, DeliveryOutcome.QUEUED, null));
    }

    @Test
    void targetsAreIndependent() {
        long toGreen = store.store(batch(ClusterName.BLUE, "a"));
        long toBlue = store.store(batch(ClusterName.GREEN, "a"));

        assertEquals(List.of(toGreen), ids(store.claimNext(ClusterName.GREEN, 10)));
        assertEquals(List.of(toBlue), ids(store.claimNext(ClusterName.BLUE, 10)));

        store.release(toGreen, Duration.ofSeconds(10), "down");
        assertEquals(1, store.stats(ClusterName.GREEN).pending());
        assertEquals(1, store.stats(ClusterName.BLUE).inFlight());
        store.complete(toBlue, DeliveryOutcome.APPLIED, null);
        assertEquals(1, store.stats(ClusterName.BLUE).delivered());
        assertEquals(0, store.stats(ClusterName.GREEN).delivered());
        assertEquals(null, store.stats(ClusterName.BLUE).lastError());
    }

    @Test
    void disjointUsersAreClaimedConcurrentlyAndNeverTheSameBatchTwice() throws Exception {
        int users = 50;
        int perUser = 20;
        for (int i = 0; i < perUser; i++) {
            for (int u = 0; u < users; u++) {
                store.store(batch(ClusterName.BLUE, "u" + u));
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
                        for (QueuedBatch claimed : store.claimNext(ClusterName.GREEN, 3)) {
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
        assertEquals(users * perUser, store.stats(ClusterName.GREEN).delivered());
    }

    @Test
    void modeChangesOnlyByCompareAndSet() {
        ModeStore modes = new InMemoryModeStore(Mode.BLUE);
        assertEquals(Mode.BLUE, modes.current());

        assertFalse(modes.compareAndSet(Mode.GREEN, Mode.DRAINING_TO_BLUE));
        assertEquals(Mode.BLUE, modes.current());

        assertTrue(modes.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN));
        assertFalse(modes.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN));
        assertEquals(Mode.DRAINING_TO_GREEN, modes.current());
    }
}
