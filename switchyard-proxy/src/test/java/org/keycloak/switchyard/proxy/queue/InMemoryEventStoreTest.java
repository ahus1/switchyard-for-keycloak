// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.proxy.TestBodies.BODY;
import static org.keycloak.switchyard.proxy.TestBodies.NONCE;
import static org.keycloak.switchyard.proxy.TestBodies.bytes;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

import io.opentelemetry.context.Context;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.keycloak.switchyard.common.ClearFields;
import org.keycloak.switchyard.common.ClientSessionSnapshot;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.FederatedUserUpsert;
import org.keycloak.switchyard.common.GrantRevoke;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SingleUseKeys;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserLogout;
import org.keycloak.switchyard.common.UserSessions;
import org.keycloak.switchyard.common.UserUpsert;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.QueuedBatch;
import org.keycloak.switchyard.proxy.common.Sequencer;
import org.keycloak.switchyard.proxy.ingestion.InMemorySequencer;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore.Admission;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore.Limits;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore.Rejection;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore.Stored;
import org.keycloak.switchyard.proxy.routing.RequestHold;
import org.keycloak.switchyard.proxy.state.InMemoryStateStore;
import org.keycloak.switchyard.proxy.state.StateStore;

public class InMemoryEventStoreTest {

    public static final class TestClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T00:00:00Z");

        public synchronized void advance(Duration duration) {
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

    public static SwitchyardBatch batch(ClusterName source, String... users) {
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), source, "26.6.4", "0123456789abcdef", "realm", 0L,
                List.of(users), List.of(), null, List.of(), null, null, null, null);
    }

    /** The batch as recorded in the recording epoch {@code epoch}. */
    public static SwitchyardBatch inEpoch(SwitchyardBatch b, String epoch) {
        return new SwitchyardBatch(b.schemaVersion(), b.batchId(), b.sourceCluster(), b.sourceVersion(), b.keyId(), b.realm(), b.createdAt(), b.userIds(),
                b.sessionIds(), b.singleUseKeys(), b.items(), b.resync(), b.unguarded(), epoch, b.attemptId());
    }

    static SwitchyardBatch sessionBatch(String user, String... sessions) {
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "0123456789abcdef", "realm", 0L,
                List.of(user), List.of(sessions), null, List.of(), null, null, null, null);
    }

    private static boolean fresh(List<QueuedBatch> claimed, long seqId) {
        return claimed.stream().filter(q -> q.seqId() == seqId).findFirst().orElseThrow().fresh();
    }

    @Test
    void aBatchIsFreshOnAnEmptyQueueAndCarriesItsAcceptanceAndTheDrainingFlag() {
        Instant accepted = clock.instant();
        long a = store.store(batch(ClusterName.BLUE, "a"), 10, Limits.inMemory(100), true).seqIdOrThrow();
        QueuedBatch claimed = store.claimNext(ClusterName.GREEN, 1).get(0);

        assertEquals(a, claimed.seqId());
        assertTrue(claimed.fresh());
        assertTrue(claimed.draining());
        assertEquals(accepted, claimed.acceptedAt());
        long b = store.store(batch(ClusterName.BLUE, "b"));
        assertFalse(store.claimNext(ClusterName.GREEN, 1).get(0).draining());
        assertTrue(b > a);
    }

    @Test
    void aBatchIsNotFreshBehindAWaitingBatch() {
        long a = store.store(batch(ClusterName.BLUE, "a"));
        long b = store.store(batch(ClusterName.BLUE, "b"));
        long otherTarget = store.store(batch(ClusterName.GREEN, "c"));

        List<QueuedBatch> claimed = store.claimNext(ClusterName.GREEN, 10);
        assertTrue(fresh(claimed, a));
        assertFalse(fresh(claimed, b));
        assertTrue(fresh(store.claimNext(ClusterName.BLUE, 10), otherTarget), "the other target's queue is empty");
    }

    @Test
    void aBatchIsNotFreshBehindABackedOffBatch() {
        long a = store.store(batch(ClusterName.BLUE, "a"));
        store.claimNext(ClusterName.GREEN, 1);
        store.release(a, Duration.ofSeconds(10), "boom");
        long b = store.store(batch(ClusterName.BLUE, "b"));

        assertFalse(fresh(store.claimNext(ClusterName.GREEN, 10), b));
    }

    @Test
    void aBatchIsFreshBehindBatchesInDeliveryOrHeldOnlyBehindOne() {
        long a = store.store(batch(ClusterName.BLUE, "u"));
        store.claimNext(ClusterName.GREEN, 1);
        long c = store.store(batch(ClusterName.BLUE, "u"));
        long d = store.store(batch(ClusterName.BLUE, "u"));
        long e = store.store(batch(ClusterName.BLUE, "x"));

        store.complete(a, DeliveryOutcome.APPLIED, null);
        List<QueuedBatch> claimed = store.claimNext(ClusterName.GREEN, 10);
        assertEquals(List.of(c, e), ids(claimed));
        assertTrue(fresh(claimed, c), "in delivery does not wait");
        assertTrue(fresh(claimed, e), "held only behind one in delivery does not wait");
        store.complete(c, DeliveryOutcome.APPLIED, null);
        assertTrue(fresh(store.claimNext(ClusterName.GREEN, 10), d));
    }

    static SwitchyardBatch keyBatch(String user, String... hashes) {
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "0123456789abcdef", "realm", 0L,
                List.of(user), List.of(), List.of(hashes), List.of(), null, null, null, null);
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
    void rejectsABatchThatWouldPassTheLimitAndAcceptsAgainWhenOneCompletes() {
        long first = store.store(batch(ClusterName.BLUE, "a"), 60, Limits.inMemory(120), false).seqIdOrThrow();
        store.store(batch(ClusterName.BLUE, "b"), 60, Limits.inMemory(120), false).seqIdOrThrow();
        assertFalse(store.store(batch(ClusterName.BLUE, "c"), 1, Limits.inMemory(120), false).accepted(), "even one byte would pass the limit");
        assertTrue(store.store(batch(ClusterName.GREEN, "d"), 60, Limits.inMemory(120), false).accepted(), "each target has its own limit");
        assertEquals(1, store.stats(ClusterName.GREEN).rejected());
        assertEquals(2, store.stats(ClusterName.GREEN).pending());

        assertTrue(store.claim(ClusterName.GREEN, first).isPresent());
        store.complete(first, DeliveryOutcome.APPLIED, null);
        assertTrue(store.store(batch(ClusterName.BLUE, "c"), 60, Limits.inMemory(120), false).accepted());
    }

    @Test
    void releaseCountsTheFailedAttemptsInTheClaimedBatchAndANewBatchStartsAtZero() {
        long a = store.store(batch(ClusterName.BLUE, "a"));
        assertEquals(0, store.claimNext(ClusterName.GREEN, 1).get(0).failedAttempts());
        store.release(a, Duration.ZERO, "boom");
        assertEquals(1, store.claim(ClusterName.GREEN, a).orElseThrow().failedAttempts());
        store.release(a, Duration.ZERO, "boom");
        assertEquals(2, store.open(ClusterName.GREEN).get(0).failedAttempts());
        assertEquals(2, store.claim(ClusterName.GREEN, a).orElseThrow().failedAttempts());

        long b = store.store(batch(ClusterName.BLUE, "b"));
        assertEquals(0, store.claim(ClusterName.GREEN, b).orElseThrow().failedAttempts());
    }

    @Test
    void aBatchWithFailedAttemptsLeavesNoEntryBehindWhenItIsPurgedOrEmptiedByALogout() {
        long purged = store.store(itemBatch(ClusterName.BLUE, sync("s1", "u", false)));
        store.claimNext(ClusterName.GREEN, 1);
        store.release(purged, Duration.ofHours(1), "down");
        long emptied = store.store(itemBatch(ClusterName.BLUE, sync("s2", "v", false)));
        store.claim(ClusterName.GREEN, emptied);
        store.release(emptied, Duration.ofHours(1), "down");

        store.store(itemBatch(ClusterName.GREEN, new SessionLogout("s2", "v")));

        assertEquals(List.of(purged), ids(store.open(ClusterName.GREEN)));
        assertTrue(store.claim(ClusterName.GREEN, emptied).isEmpty());
        assertEquals(1, store.purge(ClusterName.GREEN).count());
        assertEquals(List.of(), store.open(ClusterName.GREEN));
        assertTrue(store.claim(ClusterName.GREEN, purged).isEmpty());
        assertTrue(store.blocking(ClusterName.GREEN, Set.of("u:u", "u:v")).isEmpty());
    }

    @Test
    void purgeRemovesThePendingBatchesAndLeavesThoseInDeliveryAlone() {
        long inDelivery = store.store(batch(ClusterName.BLUE, "a"), 10, Limits.inMemory(100), false).seqIdOrThrow();
        long backedOff = store.store(batch(ClusterName.BLUE, "b"), 10, Limits.inMemory(100), false).seqIdOrThrow();
        long pending = store.store(batch(ClusterName.BLUE, "c"), 10, Limits.inMemory(100), false).seqIdOrThrow();
        long other = store.store(batch(ClusterName.GREEN, "d"));
        assertTrue(store.claim(ClusterName.GREEN, inDelivery).isPresent());
        assertTrue(store.claim(ClusterName.GREEN, backedOff).isPresent());
        store.release(backedOff, Duration.ofHours(1), "down");

        var purged = store.purge(ClusterName.GREEN);

        assertEquals(2, purged.count());
        assertEquals(backedOff, purged.fromSeqId());
        assertEquals(pending, purged.toSeqId());
        assertEquals(List.of(inDelivery), ids(store.open(ClusterName.GREEN)));
        assertEquals(1, store.stats(ClusterName.GREEN).inFlight());
        assertEquals(0, store.stats(ClusterName.GREEN).pending());
        assertEquals(List.of(other), ids(store.open(ClusterName.BLUE)), "the other target is untouched");
        store.complete(inDelivery, DeliveryOutcome.APPLIED, null);
        assertTrue(store.store(batch(ClusterName.BLUE, "e"), 90, Limits.inMemory(100), false).accepted(), "the purged bytes are free again");
        assertEquals(new SwitchyardEventStore.Purged(1, other, other), store.purge(ClusterName.BLUE));
        assertEquals(new SwitchyardEventStore.Purged(0, null, null), store.purge(ClusterName.BLUE));
    }

    // R-DLV-33
    @Test
    void anEndedEpochDiscardsItsPendingAndFailedBatchesAndTheOneInDeliveryOnceItComesBack() {
        assertEquals(Map.of(), store.followEpoch("e1"));
        long failed = store.store(inEpoch(batch(ClusterName.BLUE, "f"), "e1"));
        store.claim(ClusterName.GREEN, failed);
        store.complete(failed, DeliveryOutcome.FAILED, "refused");
        long inDelivery = store.store(inEpoch(batch(ClusterName.BLUE, "a"), "e1"));
        long backedOff = store.store(inEpoch(batch(ClusterName.BLUE, "b"), "e1"));
        long pending = store.store(inEpoch(batch(ClusterName.BLUE, "c"), "e1"));
        long other = store.store(inEpoch(batch(ClusterName.GREEN, "d"), "e1"));
        assertTrue(store.claim(ClusterName.GREEN, inDelivery).isPresent());
        assertTrue(store.claim(ClusterName.GREEN, backedOff).isPresent());
        store.release(backedOff, Duration.ofHours(1), "down");

        var discarded = store.followEpoch("e2");

        assertEquals(Map.of(ClusterName.GREEN, new SwitchyardEventStore.Purged(2, backedOff, pending, 0, 1),
                ClusterName.BLUE, new SwitchyardEventStore.Purged(1, other, other, 0, 0)), discarded);
        assertEquals(0, store.stats(ClusterName.GREEN).pending());
        assertEquals(1, store.stats(ClusterName.GREEN).inFlight(), "the batch in delivery finishes first");
        assertEquals(List.of(), store.failed(ClusterName.GREEN));
        store.release(inDelivery, Duration.ofHours(1), "down");
        assertEquals(List.of(), store.open(ClusterName.GREEN), "it is discarded rather than retried, also while its target is not ready");
        assertEquals(0, store.stats(ClusterName.GREEN).pending());
        long next = store.store(inEpoch(batch(ClusterName.BLUE, "a"), "e2"));
        assertEquals(List.of(next), ids(store.claimNext(ClusterName.GREEN, 10)), "a batch of the established epoch is delivered");
        assertEquals(Map.of(), store.followEpoch("e2"), "the same epoch discards nothing");
        assertTrue(store.blocking(ClusterName.GREEN, Set.of("u:b", "u:c")).isEmpty());
    }

    // R-DLV-33
    @Test
    void whileNoEpochIsEstablishedNoBatchIsDiscardedForItsEpochAndASleepDiscardsAll() {
        long before = store.store(batch(ClusterName.BLUE, "a"));
        assertEquals(List.of(before), ids(store.claimNext(ClusterName.GREEN, 10)), "a store that follows no epoch yet delivers every batch");
        store.complete(before, DeliveryOutcome.APPLIED, null);
        store.followEpoch("e1");
        long recorded = store.store(inEpoch(batch(ClusterName.BLUE, "b"), "e1"));

        assertEquals(Map.of(ClusterName.GREEN, new SwitchyardEventStore.Purged(1, recorded, recorded, 0, 0)), store.followEpoch(null));
        assertEquals(0, store.stats(ClusterName.GREEN).pending());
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

    private static SwitchyardBatch realmKeyBatch(String realm, String user, String... hashes) {
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "0123456789abcdef", realm, 0L,
                List.of(user), List.of(), hashes.length == 0 ? null : List.of(hashes), List.of(), null, null, null, null);
    }

    @Test
    void realmHoldKeyIsNamedOnlyByBatchesWithSingleUseKeysOfThatRealm() {
        store.store(realmKeyBatch("other", "u1", "h1"));
        store.store(realmKeyBatch("r", "u2"));
        assertFalse(store.blocking(ClusterName.GREEN, Set.of("r:r")).isPresent());

        store.store(realmKeyBatch("r", "u3", "h2"));
        assertTrue(store.blocking(ClusterName.GREEN, Set.of("r:r")).isPresent());
    }

    @Test
    void batchesOfOneRealmWithDistinctSingleUseKeysDeliverInParallel() {
        long first = store.store(realmKeyBatch("r", "u1", "h1"));
        long second = store.store(realmKeyBatch("r", "u2", "h2"));

        assertEquals(List.of(first, second), ids(store.claimNext(ClusterName.GREEN, 10)));
    }

    @Test
    void deviceCodeHoldKeyEqualsTheKeyOfItsBatch() {
        store.store(realmKeyBatch("r", "u1", SingleUseKeys.hash("dc.abc")));
        assertTrue(store.blocking(ClusterName.GREEN, RequestHold.formKeys("device_code=abc", "r")).isPresent());
        assertFalse(store.blocking(ClusterName.GREEN, RequestHold.formKeys("device_code=abd", "r")).isPresent());
    }

    @Test
    void userAndSessionKeysDoNotCollide() {
        long user = store.store(sessionBatch("x"));
        long session = store.store(sessionBatch("y", "x"));
        long noSessions = store.store(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4",
                "0123456789abcdef", "realm", 0L, List.of("z"), null, null, List.of(), null, null, null, null));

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
    void aRetriedBatchKeepsItsPlaceAndItsSuccessorsBlockedWhileOthersPass() {
        long a1 = store.store(batch(ClusterName.BLUE, "a"));
        long a2 = store.store(batch(ClusterName.BLUE, "a"));
        long ab = store.store(batch(ClusterName.BLUE, "a", "b"));
        long c = store.store(batch(ClusterName.BLUE, "c"));

        assertEquals(List.of(a1, c), ids(store.claimNext(ClusterName.GREEN, 10)));
        for (int attempt = 0; attempt < 3; attempt++) {
            store.release(a1, Duration.ofSeconds(1), "boom");
            assertTrue(store.claimNext(ClusterName.GREEN, 10).isEmpty());
            assertTrue(store.claim(ClusterName.GREEN, a2).isEmpty());
            clock.advance(Duration.ofSeconds(1));
            assertEquals(List.of(a1), ids(store.claimNext(ClusterName.GREEN, 10)));
        }
        store.complete(a1, DeliveryOutcome.APPLIED, null);
        assertTrue(store.claim(ClusterName.GREEN, ab).isEmpty());
        assertEquals(List.of(a2), ids(store.claimNext(ClusterName.GREEN, 10)));
        store.complete(a2, DeliveryOutcome.APPLIED, null);
        assertEquals(ab, store.claim(ClusterName.GREEN, ab).orElseThrow().seqId());
    }

    @Test
    void aBatchGivenUpReleasesItsSuccessors() {
        long a1 = store.store(batch(ClusterName.BLUE, "a"));
        long a2 = store.store(batch(ClusterName.BLUE, "a"));
        long ab = store.store(batch(ClusterName.BLUE, "a", "b"));
        long b = store.store(batch(ClusterName.BLUE, "b"));
        assertEquals(List.of(a1), ids(store.claimNext(ClusterName.GREEN, 10)));
        store.expire(ClusterName.GREEN, true, Duration.ofSeconds(5));
        store.release(a1, Duration.ofSeconds(1), "boom");

        clock.advance(Duration.ofSeconds(3));
        assertTrue(store.expire(ClusterName.GREEN, true, Duration.ofSeconds(5)).isEmpty());
        assertTrue(store.claim(ClusterName.GREEN, a2).isEmpty(), "a1 is due again, so it still heads the chain");
        clock.advance(Duration.ofSeconds(3));
        assertEquals(List.of(a1), store.expire(ClusterName.GREEN, true, Duration.ofSeconds(5)).stream().map(FailedBatch::seqId).toList());

        assertEquals(List.of(a2), ids(store.claimNext(ClusterName.GREEN, 10)));
        store.complete(a2, DeliveryOutcome.APPLIED, null);
        assertEquals(List.of(ab), ids(store.claimNext(ClusterName.GREEN, 10)));
        assertTrue(store.claim(ClusterName.GREEN, b).isEmpty());
        assertEquals(1, store.stats(ClusterName.GREEN).failed());
    }

    @Test
    void aBatchWithNoKeysIsReadyAtOnceAndPassesBlockedBatches() {
        long a1 = store.store(batch(ClusterName.BLUE, "a"));
        long a2 = store.store(batch(ClusterName.BLUE, "a"));
        long keyless = store.store(batch(ClusterName.BLUE));
        store.claimNext(ClusterName.GREEN, 1);
        long keyless2 = store.store(batch(ClusterName.BLUE));

        assertEquals(List.of(keyless, keyless2), ids(store.claimNext(ClusterName.GREEN, 10)));
        store.release(keyless, Duration.ofSeconds(1), "boom");
        assertEquals(List.of(), ids(store.claimNext(ClusterName.GREEN, 10)));
        clock.advance(Duration.ofSeconds(1));
        assertEquals(keyless, store.claim(ClusterName.GREEN, keyless).orElseThrow().seqId());
        assertTrue(store.claim(ClusterName.GREEN, a2).isEmpty());
        assertTrue(a1 < a2);
    }

    @Test
    void aBatchOfTheRealmHoldKeyOnlyDoesNotBlockOthersOfTheRealm() {
        long first = store.store(realmKeyBatch("r", "u", "h1"));
        long second = store.store(realmKeyBatch("r", "v", "h2"));

        assertEquals(List.of(first, second), ids(store.claimNext(ClusterName.GREEN, 10)));
    }

    @Test
    void anEchoJoinsTheChainsBehindTheBatchesThatNameItsSessionAndBlocksLaterOnes() {
        long earlier = store.store(itemBatch(ClusterName.GREEN, sync("s1", "u", true)));
        long original = storeDraining(itemBatch(ClusterName.BLUE, new SessionLogout("s1", "u"), new UserLogout("v")));
        long keyless = store.store(batch(ClusterName.GREEN));
        long later = store.store(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.GREEN, "26.6.4", "0123456789abcdef", "realm", 0L,
                List.of("w"), List.of("s1"), null, List.of(), null, null, null, null));
        long echo = store.open(ClusterName.BLUE).stream().filter(q -> q.seqId() > original).findFirst().orElseThrow().seqId();

        assertEquals(List.of(earlier, keyless), ids(store.claimNext(ClusterName.BLUE, 10)));
        assertTrue(store.claim(ClusterName.BLUE, echo).isEmpty());
        store.complete(earlier, DeliveryOutcome.APPLIED, null);
        assertTrue(store.claim(ClusterName.BLUE, later).isEmpty(), "the echo is before it");
        assertEquals(echo, store.claim(ClusterName.BLUE, echo).orElseThrow().seqId());
        store.release(echo, Duration.ofSeconds(1), "boom");
        assertTrue(store.claimNext(ClusterName.BLUE, 10).isEmpty());
        clock.advance(Duration.ofSeconds(1));
        assertEquals(List.of(echo), ids(store.claimNext(ClusterName.BLUE, 10)));
        store.complete(echo, DeliveryOutcome.APPLIED, null);
        assertEquals(List.of(later), ids(store.claimNext(ClusterName.BLUE, 10)));
    }

    @Test
    void batchesReadBackFromTheSpillJoinTheChainsInOrder(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        InMemoryEventStore spilling = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC(), dir,
                new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules());
        try {
            Limits limits = new Limits(300, 16L * 1024 * 1024 + 100_000, true);
            List<Long> same = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                same.add(spilling.store(batch(ClusterName.BLUE, "u"), 100, limits, false).seqIdOrThrow());
            }
            long other = spilling.store(batch(ClusterName.BLUE, "x"), 100, limits, false).seqIdOrThrow();
            long keyless = spilling.store(batch(ClusterName.BLUE), 100, limits, false).seqIdOrThrow();
            assertEquals(3, spilling.open(ClusterName.GREEN).size());

            List<Long> delivered = new ArrayList<>();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (delivered.size() < 8 && System.nanoTime() < deadline) {
                List<QueuedBatch> claimed = spilling.claimNext(ClusterName.GREEN, 10);
                assertTrue(claimed.stream().filter(q -> same.contains(q.seqId())).count() <= 1);
                for (QueuedBatch q : claimed) {
                    delivered.add(q.seqId());
                    spilling.complete(q.seqId(), DeliveryOutcome.APPLIED, null);
                }
                Thread.sleep(1);
            }
            assertEquals(8, delivered.size());
            assertEquals(same, delivered.stream().filter(same::contains).toList());
            assertTrue(delivered.contains(other) && delivered.contains(keyless));
        } finally {
            spilling.close();
        }
    }

    @Test
    void claimNextHonorsTheLimit() {
        Instant accepted = clock.instant();
        long a = store.store(batch(ClusterName.BLUE, "a"));
        clock.advance(Duration.ofSeconds(5));
        long b = store.store(batch(ClusterName.BLUE, "b"));
        long c = store.store(batch(ClusterName.BLUE, "c"));

        assertEquals(List.of(a, b), ids(store.claimNext(ClusterName.GREEN, 2)));
        assertEquals(List.of(c), ids(store.claimNext(ClusterName.GREEN, 2)));
        assertEquals(new TargetStats(0, 3, 0, 0, 0, 0, 0, 0, 0, 0, java.util.OptionalLong.of(a), java.util.Optional.of(accepted), 0, 0, 0, 0, 0, false, false, null, 0, 0, 0, java.util.Map.of(), null),
                store.stats(ClusterName.GREEN));
    }

    @Test
    void oldestPendingAcceptedAtFollowsTheOldestOpenBatch() {
        Instant first = clock.instant();
        long a = store.store(batch(ClusterName.BLUE, "a"));
        clock.advance(Duration.ofSeconds(7));
        Instant second = clock.instant();
        long b = store.store(batch(ClusterName.BLUE, "b"));
        assertEquals(java.util.Optional.of(first), store.stats(ClusterName.GREEN).oldestPendingAcceptedAt());
        store.claimNext(ClusterName.GREEN, 1);
        store.complete(a, DeliveryOutcome.APPLIED, null);
        assertEquals(java.util.Optional.of(second), store.stats(ClusterName.GREEN).oldestPendingAcceptedAt());
        store.claimNext(ClusterName.GREEN, 1);
        store.complete(b, DeliveryOutcome.APPLIED, null);
        assertEquals(java.util.Optional.empty(), store.stats(ClusterName.GREEN).oldestPendingAcceptedAt());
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

        assertEquals(List.of(new FailedBatch(first, rejected.batchId(), "realm", ClusterName.BLUE, "unknown role",
                org.keycloak.switchyard.common.BatchSummary.of(rejected.batchId(), "realm", rejected.items()).entries(), null)),
                store.failed(ClusterName.GREEN));
        assertEquals(List.of(second), ids(store.claimNext(ClusterName.GREEN, 10)));
        store.complete(second, DeliveryOutcome.APPLIED, null);
        TargetStats stats = store.stats(ClusterName.GREEN);
        assertEquals(1, stats.failed());
        assertEquals(1, stats.delivered());
        assertEquals(0, stats.pending() + stats.inFlight());
        assertTrue(stats.oldestPendingSeqId().isEmpty());
    }

    // R-STA-25, D-282
    @Test
    void theListOfFailedBatchesKeepsTheLatest100InTheOrderTheyFailedAndCountsTheOthers() {
        ClusterName green = ClusterName.GREEN;
        List<Long> stored = new java.util.ArrayList<>();
        for (int i = 0; i < 105; i++) {
            stored.add(store.store(batch(ClusterName.BLUE, "u" + i)));
        }
        // 50 batches fail in the opposite order of their seqIds, then 55 give up
        for (int i = 0; i < 50; i++) {
            long seqId = stored.get(104 - i);
            assertTrue(store.claim(green, seqId).isPresent());
            store.complete(seqId, DeliveryOutcome.FAILED, "bad");
        }
        for (int i = 0; i < 55; i++) {
            long seqId = stored.get(54 - i);
            assertTrue(store.claim(green, seqId).isPresent());
            store.release(seqId, Duration.ofSeconds(1), "boom");
        }
        store.expire(green, true, Duration.ofSeconds(5));
        clock.advance(Duration.ofSeconds(6));
        assertEquals(55, store.expire(green, true, Duration.ofSeconds(5)).size());

        assertEquals(100, store.failed(green).size());
        TargetStats stats = store.stats(green);
        assertEquals(105, stats.failed());
        assertEquals(5, stats.failedOmitted());
        assertEquals(105, stats.failedOpen());
        assertEquals(stored.get(104 - 5), store.failed(green).getFirst().seqId(), "the five earliest failures are left out");
        assertEquals(stored.get(54), store.failed(green).getLast().seqId(), "the batches that gave up fail in the order of their seqIds");

        assertEquals(105, store.clearFailed(green));
        assertEquals(List.of(), store.failed(green));
        stats = store.stats(green);
        assertEquals(105, stats.failed());
        assertEquals(0, stats.failedOmitted());
        assertEquals(0, stats.failedOpen());
        assertEquals(0, store.clearFailed(green));
        assertEquals(0, store.clearFailed(ClusterName.BLUE));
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
        StateStore modes = new InMemoryStateStore(Mode.BLUE, java.time.Clock.systemUTC());
        assertEquals(Mode.BLUE, modes.current().mode());

        assertFalse(modes.compareAndSet(Mode.GREEN, Mode.DRAINING_TO_BLUE, "test"));
        assertEquals(Mode.BLUE, modes.current().mode());

        assertTrue(modes.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test"));
        assertFalse(modes.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test"));
        assertEquals(Mode.DRAINING_TO_GREEN, modes.current().mode());
    }

    public static SwitchyardBatch itemBatch(ClusterName source, SwitchyardPayload... items) {
        List<String> users = java.util.Arrays.stream(items).map(SwitchyardPayload::userId).filter(java.util.Objects::nonNull).distinct().toList();
        List<String> sessions = java.util.Arrays.stream(items).map(i -> ClearFields.of(i).sessionId()).filter(java.util.Objects::nonNull).distinct().toList();
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), source, "26.6.4", "0123456789abcdef", "realm", 0L, users, sessions, null, items(items), null, null, null, null);
    }

    public static List<SwitchyardItem> items(SwitchyardPayload... payloads) {
        return java.util.Arrays.stream(payloads).map(p -> SwitchyardItem.of(p, NONCE, BODY, null, null)).toList();
    }

    static SessionSync sync(String session, String user, boolean offline, String... clients) {
        return new SessionSync(session, user, user, null, null, null, 1, 1, "LOGGED_IN", null,
                java.util.Arrays.stream(clients).map(c -> new ClientSessionSnapshot(c, null, null, 1, 1, null)).toList(), offline ? true : null);
    }

    List<SwitchyardItem> itemsOf(ClusterName target, long seqId) {
        return store.open(target).stream().filter(q -> q.seqId() == seqId).findFirst().orElseThrow().batch().items();
    }

    long storeDraining(SwitchyardBatch batch) {
        return store.store(batch, 0, Limits.inMemory(Long.MAX_VALUE), true).seqIdOrThrow();
    }

    Stored admit(SwitchyardBatch batch, boolean draining, Admission admission) {
        return store.store(batch, 10, Limits.inMemory(Long.MAX_VALUE), draining, Context.root(), admission);
    }

    @Test
    void eachStoreStartsWithFreshQueueIdsAndOnlyAPurgeReplacesThePurgedTargetsId() {
        String blue = store.queueId(ClusterName.BLUE);
        String green = store.queueId(ClusterName.GREEN);
        InMemoryEventStore restarted = new InMemoryEventStore(new InMemorySequencer(), clock);

        assertNotEquals(blue, green);
        assertNotEquals(blue, restarted.queueId(ClusterName.BLUE), "a restart replaces both IDs (R-DLV-29)");
        assertNotEquals(green, restarted.queueId(ClusterName.GREEN));
        long seqId = store.store(batch(ClusterName.BLUE, "a"));
        assertTrue(store.claim(ClusterName.GREEN, seqId).isPresent());
        store.complete(seqId, DeliveryOutcome.APPLIED, null);
        assertEquals(green, store.queueId(ClusterName.GREEN), "work does not replace it");
        store.purge(ClusterName.GREEN);
        String purged = store.queueId(ClusterName.GREEN);
        assertNotEquals(green, purged, "a purge replaces the purged queue's ID (R-PRX-37)");
        assertEquals(blue, store.queueId(ClusterName.BLUE), "and only that one");
        store.purge(ClusterName.GREEN);
        assertNotEquals(purged, store.queueId(ClusterName.GREEN), "also when the queue was empty");
    }

    @Test
    void aBatchRefusedAtAdmissionTakesNoSeqIdAndChangesNoQueue() {
        long queued = store.store(itemBatch(ClusterName.GREEN, sync("s1", "u", false)));
        for (Rejection reason : List.of(Rejection.EPOCH, Rejection.DEADLINE, Rejection.QUEUE_ID)) {
            List<String> seen = new ArrayList<>();

            Stored refused = admit(itemBatch(ClusterName.BLUE, new SessionLogout("s1", "u")), true, id -> {
                seen.add(id);
                return reason;
            });

            assertEquals(reason, refused.rejection());
            assertEquals(0, refused.seqId());
            assertEquals(List.of(store.queueId(ClusterName.GREEN)), seen, "the check sees the target queue's current ID");
            assertEquals(store.queueId(ClusterName.GREEN), refused.queueId(), "and the refusal returns it (R-ING-10)");
            assertEquals(items(sync("s1", "u", false)), itemsOf(ClusterName.BLUE, queued), "the refused logout drops nothing");
            assertEquals(1, store.stats(ClusterName.BLUE).pending(), "nor is it echoed while draining");
            assertEquals(0, store.stats(ClusterName.BLUE).droppedItems());
            assertEquals(0, store.stats(ClusterName.GREEN).pending());
            assertEquals(0, store.stats(ClusterName.GREEN).rejected(), "a refusal at admission is no rejection of the queue");
        }
        Stored accepted = admit(batch(ClusterName.BLUE, "a"), false, id -> null);

        assertEquals(queued + 1, accepted.seqIdOrThrow(), "the refusals took no seqId");
        assertEquals(store.queueId(ClusterName.GREEN), accepted.queueId(), "an accepted batch carries the ID that accepted it (R-ING-8)");
    }

    @Test
    void aPurgeCannotSlipBetweenTheAdmissionCheckAndTheStore() throws Exception {
        String before = store.queueId(ClusterName.GREEN);
        Admission expectBefore = id -> id.equals(before) ? null : Rejection.QUEUE_ID;
        CountDownLatch checking = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Stored> admitted = pool.submit(() -> admit(batch(ClusterName.BLUE, "a"), false, id -> {
                checking.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return expectBefore.check(id);
            }));
            assertTrue(checking.await(5, TimeUnit.SECONDS));
            Future<SwitchyardEventStore.Purged> purge = pool.submit(() -> store.purge(ClusterName.GREEN));
            assertThrows(TimeoutException.class, () -> purge.get(100, TimeUnit.MILLISECONDS), "the purge waits for the admission");
            release.countDown();

            assertEquals(before, admitted.get(5, TimeUnit.SECONDS).queueId());
            assertEquals(1, purge.get(5, TimeUnit.SECONDS).count(), "the batch admitted under the previous ID is purged with its queue");
            Stored late = admit(batch(ClusterName.BLUE, "b"), false, expectBefore);
            assertEquals(Rejection.QUEUE_ID, late.rejection(), "work checked against the previous queue cannot enter its replacement");
            assertEquals(store.queueId(ClusterName.GREEN), late.queueId());
            assertNotEquals(before, late.queueId());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void sessionLogoutDropsTheSameSessionInTheSameFormFromTheOtherClustersQueue() {
        SessionSync online = sync("s1", "u", false);
        SessionSync offline = sync("s1", "u", true);
        SessionSync other = sync("s2", "u", false);
        long queued = store.store(itemBatch(ClusterName.GREEN, online, offline, other));

        store.store(itemBatch(ClusterName.BLUE, new SessionLogout("s1", "u")));

        assertEquals(items(offline, other), itemsOf(ClusterName.BLUE, queued));
        assertEquals(1, store.stats(ClusterName.BLUE).droppedItems());
        store.store(itemBatch(ClusterName.BLUE, new SessionLogout("s1", "u", true)));
        assertEquals(items(other), itemsOf(ClusterName.BLUE, queued));
        assertEquals(2, store.stats(ClusterName.BLUE).droppedItems());
        assertEquals(0, store.stats(ClusterName.GREEN).droppedItems());
    }

    @Test
    void userLogoutDropsTheUsersOnlineSessionsOnly() {
        SessionSync mine = sync("s1", "u", false);
        SessionSync mineOffline = sync("s2", "u", true);
        SessionSync others = sync("s3", "v", false);
        long queued = store.store(itemBatch(ClusterName.GREEN, mine, mineOffline, others));

        store.store(itemBatch(ClusterName.BLUE, new UserLogout("u")));

        assertEquals(items(mineOffline, others), itemsOf(ClusterName.BLUE, queued));
    }

    @Test
    void grantRevokeDropsTheUsersOfflineSessionsThatListTheClient() {
        SessionSync listed = sync("s1", "u", true, "app", "other");
        SessionSync unlisted = sync("s2", "u", true, "other");
        SessionSync online = sync("s3", "u", false, "app");
        SessionSync otherUser = sync("s4", "v", true, "app");
        long queued = store.store(itemBatch(ClusterName.GREEN, listed, unlisted, online, otherUser));

        store.store(itemBatch(ClusterName.BLUE, new GrantRevoke("u", "app", null)));

        assertEquals(items(unlisted, online, otherUser), itemsOf(ClusterName.BLUE, queued));
    }

    @Test
    void aClaimedBatchIsNotSupersededButTheLogoutDropsLaterSnapshots() {
        SessionSync snapshot = sync("s1", "u", false);
        long claimed = store.store(itemBatch(ClusterName.GREEN, snapshot));
        assertTrue(store.claim(ClusterName.BLUE, claimed).isPresent());

        store.store(itemBatch(ClusterName.BLUE, new SessionLogout("s1", "u")));
        assertEquals(items(snapshot), itemsOf(ClusterName.BLUE, claimed));
        assertEquals(0, store.stats(ClusterName.BLUE).droppedItems());

        assertTrue(ingest(itemBatch(ClusterName.GREEN, snapshot)).parked());
        assertEquals(1, store.stats(ClusterName.BLUE).droppedItems());
    }

    private SwitchyardEventStore.Stored ingest(SwitchyardBatch batch) {
        return store.store(batch, 0, SwitchyardEventStore.Limits.inMemory(Long.MAX_VALUE), false);
    }

    @Test
    void aSnapshotThatAnOpenLogoutOfTheOtherClusterSupersedesIsDroppedIncludingClaimedLogouts() {
        SessionSync other = sync("s2", "u", false);
        long logout = store.store(itemBatch(ClusterName.GREEN, new SessionLogout("s1", "u")));
        long userLogout = store.store(itemBatch(ClusterName.GREEN, new UserLogout("v")));
        assertTrue(store.claim(ClusterName.BLUE, logout).isPresent());

        long dropped = store.store(itemBatch(ClusterName.BLUE, sync("s1", "u", false), other, sync("s9", "v", false), sync("s8", "v", true)));

        assertEquals(items(other, sync("s8", "v", true)), itemsOf(ClusterName.GREEN, dropped));
        assertEquals(2, store.stats(ClusterName.GREEN).droppedItems());
        assertEquals(0, store.stats(ClusterName.BLUE).droppedItems());
        assertEquals(1, itemsOf(ClusterName.BLUE, userLogout).size());
    }

    // R-PRX-24: a deletion drops every snapshot of the user from the other cluster's unclaimed batches
    @Test
    void userDeleteDropsTheUsersSnapshotsFromTheOtherClustersQueueButNotAClaimedBatch() {
        SwitchyardPayload[] mine = {upsert("u"), federatedUpsert("u"), new UserSessions("u", List.of("s1"), List.of()), sync("s1", "u", false), sync("s2", "u", true)};
        long claimed = store.store(itemBatch(ClusterName.GREEN, upsert("u")));
        assertTrue(store.claim(ClusterName.BLUE, claimed).isPresent());
        long queued = store.store(itemBatch(ClusterName.GREEN, mine[0], mine[1], mine[2], mine[3], mine[4], upsert("v"), sync("s3", "v", false)));

        store.store(itemBatch(ClusterName.BLUE, new UserDelete("u")));

        assertEquals(items(upsert("v"), sync("s3", "v", false)), itemsOf(ClusterName.BLUE, queued));
        assertEquals(items(upsert("u")), itemsOf(ClusterName.BLUE, claimed));
        assertEquals(5, store.stats(ClusterName.BLUE).droppedItems());
    }

    // R-PRX-25: a snapshot or deletion of the user read before the other cluster's deletion reached this one is dropped, the deletion claimed or not
    @Test
    void aSnapshotOrDeletionOfAUserThatAPendingDeletionOfTheOtherClusterSupersedesIsDropped() {
        long delete = store.store(itemBatch(ClusterName.GREEN, new UserDelete("u")));
        assertTrue(store.claim(ClusterName.BLUE, delete).isPresent());

        long dropped = store.store(itemBatch(ClusterName.BLUE, upsert("u"), federatedUpsert("u"), new UserSessions("u", List.of(), List.of()),
                sync("s1", "u", true), new UserDelete("u"), new UserLogout("u"), upsert("v")));

        assertEquals(items(new UserLogout("u"), upsert("v")), itemsOf(ClusterName.GREEN, dropped));
        assertEquals(5, store.stats(ClusterName.GREEN).droppedItems());
    }

    public static UserUpsert upsert(String user) {
        return new UserUpsert(user, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    static FederatedUserUpsert federatedUpsert(String user) {
        return new FederatedUserUpsert(user, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    @Test
    void aBatchWithAllItemsDroppedAtIngestTakesNoSeqIdAndIsNotQueued() {
        long logout = store.store(itemBatch(ClusterName.GREEN, new SessionLogout("s1", "u")));

        assertTrue(ingest(itemBatch(ClusterName.BLUE, sync("s1", "u", false))).parked());

        assertEquals(Set.of(logout), Set.copyOf(ids(store.claimNext(ClusterName.BLUE, 5))));
        assertEquals(List.of(), ids(store.open(ClusterName.GREEN)));
        assertEquals(1, store.stats(ClusterName.GREEN).droppedItems());
    }

    @Test
    void aBatchThatOnlyShrinksKeepsItsPlaceInTheChainsOfItsKeys() {
        long shrunk = store.store(itemBatch(ClusterName.BLUE, sync("s1", "u", false), sync("s2", "u", false)));
        long behind = store.store(itemBatch(ClusterName.BLUE, sync("s3", "u", false)));

        store.store(itemBatch(ClusterName.GREEN, new SessionLogout("s1", "u")));

        assertEquals(items(sync("s2", "u", false)), itemsOf(ClusterName.GREEN, shrunk));
        assertEquals(List.of(shrunk), ids(store.claimNext(ClusterName.GREEN, 5)), "the batch still blocks the one behind it through the user");
        store.complete(shrunk, DeliveryOutcome.APPLIED, null);
        assertEquals(List.of(behind), ids(store.claimNext(ClusterName.GREEN, 5)));
        assertEquals(1, store.stats(ClusterName.GREEN).droppedItems());
    }

    @Test
    void aBatchThatLosesItsLastItemEndsAtOnceAndReleasesTheOnesBehindIt() {
        long emptied = store.store(itemBatch(ClusterName.BLUE, sync("s1", "u", false)));
        long behind = store.store(itemBatch(ClusterName.BLUE, sync("s2", "u", false)));
        long unrelated = store.store(itemBatch(ClusterName.BLUE, sync("s3", "v", false)));

        store.store(itemBatch(ClusterName.GREEN, new SessionLogout("s1", "u")));

        assertEquals(List.of(behind, unrelated), ids(store.open(ClusterName.GREEN)));
        TargetStats stats = store.stats(ClusterName.GREEN);
        assertEquals(2, stats.pending());
        assertEquals(0, stats.inFlight());
        assertEquals(1, stats.droppedItems());
        assertEquals(0, stats.delivered());
        assertEquals(List.of(behind, unrelated), ids(store.claimNext(ClusterName.GREEN, 5)), "the emptied batch is not delivered, and the next one is ready");
        assertFalse(ids(store.open(ClusterName.GREEN)).contains(emptied));
        assertFalse(store.blocking(ClusterName.GREEN, Set.of("s:s1")).isPresent());
        assertTrue(store.blocking(ClusterName.GREEN, Set.of("u:u")).isPresent());
        assertEquals(List.of(), store.failed(ClusterName.GREEN));
    }

    @Test
    void aBatchInDeliveryIsNotPrunedAndEndsAsItDoes() {
        long claimed = store.store(itemBatch(ClusterName.BLUE, sync("s1", "u", false)));
        assertEquals(List.of(claimed), ids(store.claimNext(ClusterName.GREEN, 1)));

        store.store(itemBatch(ClusterName.GREEN, new SessionLogout("s1", "u")));

        assertEquals(items(sync("s1", "u", false)), itemsOf(ClusterName.GREEN, claimed));
        assertEquals(1, store.stats(ClusterName.GREEN).inFlight());
        assertEquals(0, store.stats(ClusterName.GREEN).droppedItems());
        store.complete(claimed, DeliveryOutcome.APPLIED, null);
        assertEquals(1, store.stats(ClusterName.GREEN).delivered());
    }

    @Test
    void aBatchInBackoffThatLosesItsLastItemEndsAndDoesNotExpire() {
        long failing = store.store(itemBatch(ClusterName.BLUE, sync("s1", "u", false)));
        store.claimNext(ClusterName.GREEN, 1);
        store.release(failing, Duration.ofSeconds(10), "boom");

        store.store(itemBatch(ClusterName.GREEN, new UserLogout("u")));

        assertEquals(List.of(), store.open(ClusterName.GREEN));
        assertEquals(0, store.stats(ClusterName.GREEN).pending());
        assertEquals(List.of(), store.expire(ClusterName.GREEN, true, Duration.ZERO));
    }

    static Stream<Arguments> logoutsAndTheirVictims() {
        return Stream.of(
                Arguments.of(new SessionLogout("s1", "u"), sync("s1", "u", false)),
                Arguments.of(new UserLogout("u"), sync("s1", "u", false)),
                Arguments.of(new GrantRevoke("u", "app", null), sync("s1", "u", true, "app")),
                Arguments.of(new UserDelete("u"), sync("s1", "u", true)),
                Arguments.of(new UserDelete("u"), upsert("u")),
                Arguments.of(new UserDelete("u"), federatedUpsert("u")),
                Arguments.of(new UserDelete("u"), new UserSessions("u", List.of("s1"), List.of())));
    }

    @ParameterizedTest
    @MethodSource("logoutsAndTheirVictims")
    void aLogoutOfEveryKindDropsTheQueuedItemsItRemovesAndSparesTheOthers(SwitchyardPayload logout, SwitchyardPayload victim) {
        long victims = store.store(itemBatch(ClusterName.BLUE, victim, sync("s9", "w", false)));
        long alone = store.store(itemBatch(ClusterName.BLUE, victim));

        store.store(itemBatch(ClusterName.GREEN, logout));

        assertEquals(items(sync("s9", "w", false)), itemsOf(ClusterName.GREEN, victims));
        assertEquals(List.of(victims), ids(store.open(ClusterName.GREEN)), "the batch with nothing left ends");
        assertEquals(2, store.stats(ClusterName.GREEN).droppedItems());
        assertFalse(ids(store.open(ClusterName.GREEN)).contains(alone));
        assertEquals(List.of(victims), ids(store.claimNext(ClusterName.GREEN, 5)));
    }

    @ParameterizedTest
    @MethodSource("logoutsAndTheirVictims")
    void aQueuedLogoutOfEveryKindDropsTheItemsOfALaterBatchThatItRemoves(SwitchyardPayload logout, SwitchyardPayload victim) {
        store.store(itemBatch(ClusterName.GREEN, logout));
        long claimed = ids(store.claimNext(ClusterName.BLUE, 1)).get(0);

        long later = store.store(itemBatch(ClusterName.BLUE, victim, sync("s9", "w", false)));

        assertEquals(items(sync("s9", "w", false)), itemsOf(ClusterName.GREEN, later), "a logout in delivery still drops");
        SwitchyardEventStore.Stored emptied = ingest(itemBatch(ClusterName.BLUE, victim));
        assertTrue(emptied.parked(), "a batch emptied at ingest takes no seqId and is not queued (R-PRX-25, R-PRX-84)");
        assertEquals(1, ids(store.open(ClusterName.GREEN)).size());
        assertEquals(2, store.stats(ClusterName.GREEN).droppedItems());
        store.complete(claimed, DeliveryOutcome.APPLIED, null);
        long afterEnd = store.store(itemBatch(ClusterName.BLUE, victim));
        assertEquals(items(victim), itemsOf(ClusterName.GREEN, afterEnd), "an ended logout drops nothing");
    }

    @Test
    void whileDrainingLogoutsAreAlsoQueuedForItsSourceAfterEveryBatchNamingTheSession() {
        long earlier = store.store(itemBatch(ClusterName.GREEN, sync("s1", "u", true)));
        SessionLogout logout = new SessionLogout("s1", "u");

        long original = storeDraining(itemBatch(ClusterName.BLUE, logout, new UserLogout("v")));

        List<QueuedBatch> source = store.open(ClusterName.BLUE);
        assertEquals(2, source.size());
        QueuedBatch echo = source.get(1);
        assertTrue(echo.seqId() > original);
        assertEquals(ClusterName.GREEN, echo.batch().sourceCluster());
        assertEquals("realm", echo.batch().realm());
        assertEquals("26.6.4", echo.batch().sourceVersion(), "the items come from the original batch");
        assertEquals(items(logout, new UserLogout("v")), echo.batch().items());
        assertEquals(List.of("u", "v"), echo.batch().userIds());
        assertEquals(List.of("s1"), echo.batch().sessionIds());
        assertEquals(2, store.stats(ClusterName.BLUE).echoedLogouts());
        assertEquals(0, store.stats(ClusterName.GREEN).echoedLogouts());
        assertEquals(List.of(earlier), ids(store.claimNext(ClusterName.BLUE, 5)), "the echo waits for the batch that names the session");
        assertEquals(List.of(original), ids(store.claimNext(ClusterName.GREEN, 5)));
    }

    @Test
    void noEchoInSteadyModes() {
        store.store(itemBatch(ClusterName.BLUE, new SessionLogout("s1", "u")));
        assertEquals(List.of(), store.open(ClusterName.BLUE));

        assertEquals(0, store.stats(ClusterName.BLUE).echoedLogouts());
    }

    @Test
    void whileDrainingAGrantRevokeAloneIsEchoedWithoutSessionIds() {
        GrantRevoke revoke = new GrantRevoke("u", "app", null);

        long original = storeDraining(itemBatch(ClusterName.BLUE, revoke));

        List<QueuedBatch> source = store.open(ClusterName.BLUE);
        assertEquals(1, source.size());
        assertTrue(source.get(0).seqId() > original);
        assertEquals(items(revoke), source.get(0).batch().items());
        assertEquals(List.of("u"), source.get(0).batch().userIds());
        assertEquals(List.of(), source.get(0).batch().sessionIds());
        assertEquals(1, store.stats(ClusterName.BLUE).echoedLogouts());
    }

    @Test
    void supersedeDropAndEchoPassNonceAndBodyThroughUnchangedAndKeepTheAuthenticatedHeader() {
        SwitchyardItem snapshot = new SwitchyardItem(SessionSync.TYPE, ClearFields.of(sync("s1", "u", false)), bytes("n-snapshot"), bytes("b-snapshot"), null, null);
        SwitchyardItem kept = new SwitchyardItem(SessionSync.TYPE, ClearFields.of(sync("s2", "u", false)), bytes("n-kept"), bytes("b-kept"), null, null);
        SwitchyardItem logout = new SwitchyardItem(SessionLogout.TYPE, ClearFields.of(new SessionLogout("s1", "u")), bytes("n-logout"), bytes("b-logout"), null, null);
        SwitchyardBatch original = new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "fedcba9876543210",
                "realm", 0L, List.of("u"), List.of("s1"), null, List.of(logout), null, null, null, null);
        long queued = store.store(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.GREEN, "26.6.4", "fedcba9876543210",
                "realm", 0L, List.of("u"), List.of("s1", "s2"), null, List.of(snapshot, kept), null, null, null, null));

        storeDraining(original);

        assertEquals(List.of(kept), itemsOf(ClusterName.BLUE, queued));
        SwitchyardBatch echo = store.open(ClusterName.BLUE).get(1).batch();
        assertEquals(List.of(logout), echo.items());
        assertEquals(original.schemaVersion(), echo.schemaVersion());
        assertEquals("fedcba9876543210", echo.keyId());
        assertEquals("realm", echo.realm());
        assertEquals("26.6.4", echo.sourceVersion());
    }

    private static void assertCounts(InMemoryEventStore.Counts counts, long pending, long pendingBytes, long inFlight, long inFlightBytes, long failing, long failingBytes) {
        assertEquals(new InMemoryEventStore.Counts(pending, inFlight, failing, pendingBytes, inFlightBytes, failingBytes), counts);
    }

    @Test
    void theCountsFollowEveryEndOfABatch() {
        Limits limits = Limits.inMemory(1000);
        long a = store.store(batch(ClusterName.BLUE, "a"), 10, limits, false).seqIdOrThrow();
        long b = store.store(batch(ClusterName.BLUE, "b"), 20, limits, false).seqIdOrThrow();
        long c = store.store(batch(ClusterName.BLUE, "c"), 40, limits, false).seqIdOrThrow();
        store.store(batch(ClusterName.BLUE, "d"), 80, limits, false);
        ClusterName green = ClusterName.GREEN;
        assertCounts(store.counts(green), 4, 150, 0, 0, 0, 0);

        store.claim(green, a);
        store.claim(green, b);
        assertCounts(store.counts(green), 2, 120, 2, 30, 0, 0);
        TargetStats claimed = store.stats(green);
        assertEquals(2, claimed.pending());
        assertEquals(2, claimed.inFlight());
        assertEquals(a, claimed.oldestPendingSeqId().getAsLong());

        store.complete(a, DeliveryOutcome.APPLIED, null);
        assertCounts(store.counts(green), 2, 120, 1, 20, 0, 0);
        assertEquals(b, store.stats(green).oldestPendingSeqId().getAsLong());

        store.release(b, Duration.ofSeconds(1), "boom");
        assertCounts(store.counts(green), 3, 140, 0, 0, 1, 20);
        store.claim(green, c);
        assertCounts(store.counts(green), 2, 100, 1, 40, 1, 20);

        clock.advance(Duration.ofSeconds(1));
        store.claim(green, b);
        store.complete(b, DeliveryOutcome.FAILED, "bad");
        assertCounts(store.counts(green), 1, 80, 1, 40, 0, 0);

        store.release(c, Duration.ofSeconds(1), "boom");
        store.expire(green, true, Duration.ofSeconds(5));
        clock.advance(Duration.ofSeconds(6));
        assertEquals(List.of(c), ids2(store.expire(green, true, Duration.ofSeconds(5))));
        assertCounts(store.counts(green), 1, 80, 0, 0, 0, 0);
        assertEquals(2, store.stats(green).failed());

        assertEquals(1, store.purge(green).count());
        assertCounts(store.counts(green), 0, 0, 0, 0, 0, 0);
        assertTrue(store.stats(green).oldestPendingSeqId().isEmpty());
        assertTrue(store.stats(green).oldestPendingAcceptedAt().isEmpty());
    }

    @Test
    void theOldestAcceptedTimeIsTheHeadsAndMovesWithIt() {
        Instant first = clock.instant();
        long a = store.store(batch(ClusterName.BLUE, "a"));
        clock.advance(Duration.ofSeconds(5));
        long b = store.store(batch(ClusterName.BLUE, "b"));

        assertEquals(first, store.stats(ClusterName.GREEN).oldestPendingAcceptedAt().orElseThrow());
        store.claim(ClusterName.GREEN, a);
        store.complete(a, DeliveryOutcome.APPLIED, null);
        assertEquals(first.plusSeconds(5), store.stats(ClusterName.GREEN).oldestPendingAcceptedAt().orElseThrow());
        assertEquals(b, store.stats(ClusterName.GREEN).oldestPendingSeqId().getAsLong());
    }

    @Test
    void expiryCountsOnlyTheTimeWhileTheTargetIsReady() {
        Duration max = Duration.ofSeconds(10);
        long a = store.store(batch(ClusterName.BLUE, "a"));
        store.store(batch(ClusterName.BLUE, "b"));
        store.claim(ClusterName.GREEN, a);
        store.expire(ClusterName.GREEN, true, max);
        store.release(a, Duration.ofSeconds(1), "boom");

        clock.advance(Duration.ofSeconds(8));
        assertTrue(store.expire(ClusterName.GREEN, false, max).isEmpty());
        clock.advance(Duration.ofSeconds(8));
        assertTrue(store.expire(ClusterName.GREEN, true, max).isEmpty(), "the check before it found the target not ready");
        clock.advance(Duration.ofSeconds(8));
        assertTrue(store.expire(ClusterName.GREEN, true, max).isEmpty(), "8 seconds of failing time so far");
        clock.advance(Duration.ofSeconds(3));
        assertEquals(List.of(a), ids2(store.expire(ClusterName.GREEN, true, max)));
        assertEquals(1, store.counts(ClusterName.GREEN).pending());
        assertEquals(0, store.counts(ClusterName.GREEN).failing());
    }

    @Test
    void aBatchInDeliveryIsNotGivenUpAndAnEndedOneLeavesTheFailingSet() {
        Duration max = Duration.ofSeconds(5);
        long a = store.store(batch(ClusterName.BLUE, "a"));
        store.claim(ClusterName.GREEN, a);
        store.expire(ClusterName.GREEN, true, max);
        store.release(a, Duration.ZERO, "boom");
        store.claim(ClusterName.GREEN, a);

        clock.advance(Duration.ofSeconds(20));
        assertTrue(store.expire(ClusterName.GREEN, true, max).isEmpty());
        assertEquals(1, store.counts(ClusterName.GREEN).failing());
        store.complete(a, DeliveryOutcome.APPLIED, null);
        assertEquals(0, store.counts(ClusterName.GREEN).failing());
    }

    @Test
    void aBatchWaitsForTheLagWhenOneIsReadyOrInBackoffAndNotWhenAllAreHeldBack() {
        store.store(batch(ClusterName.BLUE, "u"));
        store.claimNext(ClusterName.GREEN, 1);
        long b = store.store(batch(ClusterName.BLUE, "u", "x"));
        long c = store.store(batch(ClusterName.BLUE, "x"));
        long d = store.store(batch(ClusterName.BLUE, "y"));
        long e = store.store(batch(ClusterName.BLUE, "z"));

        List<QueuedBatch> open = store.open(ClusterName.GREEN);
        assertTrue(fresh(open, b));
        assertTrue(fresh(open, c), "held back by batches that wait on the one in delivery: nothing can be claimed");
        assertTrue(fresh(open, d));
        assertFalse(fresh(open, e), "d is ready");
    }

    @Test
    void theStageOfABatchCompletesWithItsEndAndNotWithAFailedAttempt() {
        long seqId = store.store(batch(ClusterName.BLUE, "a"));
        java.util.concurrent.CompletableFuture<Void> stage = store.blocking(ClusterName.GREEN, Set.of("u:a")).orElseThrow().toCompletableFuture();
        assertFalse(store.blocking(ClusterName.GREEN, Set.of("u:other")).isPresent());

        store.claimNext(ClusterName.GREEN, 1);
        store.release(seqId, Duration.ofSeconds(1), "down");
        assertFalse(stage.isDone(), "a retry keeps the batch queued");

        clock.advance(Duration.ofSeconds(2));
        store.claimNext(ClusterName.GREEN, 1);
        store.complete(seqId, DeliveryOutcome.APPLIED, null);
        assertTrue(stage.isDone());
        assertFalse(store.blocking(ClusterName.GREEN, Set.of("u:a")).isPresent());
    }

    @Test
    void theStageIsTheOneOfTheLatestBatchThatNamesAKey() {
        long first = store.store(batch(ClusterName.BLUE, "a"));
        long last = store.store(batch(ClusterName.BLUE, "a"));
        var stage = store.blocking(ClusterName.GREEN, Set.of("u:a", "u:b")).orElseThrow().toCompletableFuture();

        store.claimNext(ClusterName.GREEN, 1);
        store.complete(first, DeliveryOutcome.APPLIED, null);
        assertFalse(stage.isDone(), "the first batch is not the latest");
        store.claimNext(ClusterName.GREEN, 1);
        store.complete(last, DeliveryOutcome.APPLIED, null);
        assertTrue(stage.isDone());
    }

    @Test
    void aGivenUpBatchAndAPurgeCompleteTheirStagesOutsideTheLock() {
        long seqId = store.store(batch(ClusterName.BLUE, "a"));
        store.store(batch(ClusterName.BLUE, "b"));
        var given = store.blocking(ClusterName.GREEN, Set.of("u:a")).orElseThrow().toCompletableFuture();
        var purged = store.blocking(ClusterName.GREEN, Set.of("u:b")).orElseThrow().toCompletableFuture();
        boolean[] underLock = new boolean[1];
        purged.thenRun(() -> underLock[0] = store.holdsLock());

        store.claimNext(ClusterName.GREEN, 1);
        store.release(seqId, Duration.ofSeconds(1), "down");
        clock.advance(Duration.ofMinutes(10));
        store.expire(ClusterName.GREEN, true, Duration.ofMinutes(5));
        clock.advance(Duration.ofMinutes(10));
        store.expire(ClusterName.GREEN, true, Duration.ofMinutes(5));
        assertTrue(given.isDone());

        store.purge(ClusterName.GREEN);
        assertTrue(purged.isDone());
        assertFalse(underLock[0], "no waiter runs under the store's lock");
    }

    @Test
    void anEmptiedBatchCompletesItsStage() {
        store.store(itemBatch(ClusterName.GREEN, sync("s1", "u", false)));
        var stage = store.blocking(ClusterName.BLUE, Set.of("u:u")).orElseThrow().toCompletableFuture();

        store.store(itemBatch(ClusterName.BLUE, new UserLogout("u")));

        assertTrue(stage.isDone());
        assertFalse(store.blocking(ClusterName.BLUE, Set.of("u:u")).isPresent());
    }

    private static List<Long> ids2(List<FailedBatch> failed) {
        return failed.stream().map(FailedBatch::seqId).toList();
    }
}
