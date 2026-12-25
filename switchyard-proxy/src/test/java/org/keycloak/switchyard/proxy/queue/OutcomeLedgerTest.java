// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.batch;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.itemBatch;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.sync;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.upsert;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.ObligationOutcomes.Failure;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.proxy.common.QueuedBatch;
import org.keycloak.switchyard.proxy.ingestion.InMemorySequencer;
import org.keycloak.switchyard.proxy.queue.OutcomeLedger.AttemptKey;
import org.keycloak.switchyard.proxy.queue.OutcomeLedger.AttemptOutcome;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore.Limits;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore.ParkedKey;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore.Rejection;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore.Stored;

/**
 * The original items of an attempt through queueing, suppression, spill, parking, echo and the separate resync of parked keys (R-DLV-26, R-DLV-27, R-DLV-30,
 * R-PRX-84, R-TST-32, R-TST-36).
 */
public class OutcomeLedgerTest {

    private static final ClusterName BLUE = ClusterName.BLUE;
    private static final ClusterName GREEN = ClusterName.GREEN;
    private static final Limits THREE = new Limits(300, 16L * 1024 * 1024 + 100_000, true);
    private static final Limits FROM_BEHIND = new Limits(1_000_000, 1_000_000, false, true);
    private static final Limits FROM_SERVED = new Limits(1_000_000, 1_000_000, false, false);

    @TempDir
    Path dir;

    private final OutcomeLedger ledger = new OutcomeLedger();
    private InMemoryEventStore store;

    @BeforeEach
    void open() {
        store = new InMemoryEventStore(new InMemorySequencer(), new InMemoryEventStoreTest.TestClock(), dir, new ObjectMapper().findAndRegisterModules());
        store.trackOutcomes(ledger);
    }

    @AfterEach
    void close() {
        store.close();
    }

    /** The batch as one attempt of a group, its items carrying the obligations in order. */
    public static SwitchyardBatch attempt(SwitchyardBatch b, UUID group, String... obligations) {
        List<SwitchyardItem> items = new ArrayList<>();
        for (int i = 0; i < b.items().size(); i++) {
            SwitchyardItem item = b.items().get(i);
            items.add(new SwitchyardItem(item.type(), item.clear(), item.nonce(), item.body(), obligations[i], group));
        }
        return new SwitchyardBatch(b.schemaVersion(), b.batchId(), b.sourceCluster(), b.sourceVersion(), b.keyId(), b.realm(), b.createdAt(), b.userIds(),
                b.sessionIds(), b.singleUseKeys(), items, b.resync(), b.unguarded(), "epoch-1", UUID.randomUUID());
    }

    static SwitchyardBatch resync(SwitchyardBatch b) {
        return new SwitchyardBatch(b.schemaVersion(), b.batchId(), b.sourceCluster(), b.sourceVersion(), b.keyId(), b.realm(), b.createdAt(), b.userIds(),
                b.sessionIds(), b.singleUseKeys(), b.items(), Boolean.TRUE, b.unguarded(), "epoch-1", null);
    }

    static AttemptKey key(SwitchyardBatch attempt) {
        return new AttemptKey(attempt.sourceCluster(), attempt.realm(), attempt.recordingEpoch(), attempt.attemptId());
    }

    private long store(SwitchyardBatch batch) {
        return store.store(batch, 10, Limits.inMemory(Long.MAX_VALUE), false).seqIdOrThrow();
    }

    private void deliver(ClusterName target) {
        for (QueuedBatch claimed : store.claimNext(target, 100)) {
            store.complete(claimed.seqId(), DeliveryOutcome.APPLIED, null);
        }
    }

    /** Delivers everything queued for GREEN, spill included, until it is no longer behind its spill. */
    private void catchUpGreen() {
        Awaitility.await().pollInSameThread().pollInterval(Duration.ofMillis(1)).until(() -> {
            deliver(GREEN);
            return !store.behindSpill(GREEN) && store.stats(GREEN).pending() == 0;
        });
    }

    /** GREEN spills: five batches from BLUE, of which three fit in memory, so what GREEN writes meanwhile is split. */
    private void spillGreen() {
        for (int i = 0; i < 5; i++) {
            store.store(batch(BLUE, "b" + i), 100, THREE, false).seqIdOrThrow();
        }
        assertTrue(store.behindSpill(GREEN));
    }

    private boolean idle(ClusterName source) {
        return store.direction(source).idle();
    }

    @Test
    void eachBusyStateKeepsOnlyItsOwnDirectionFromIdle() {
        assertTrue(idle(BLUE) && idle(GREEN));
        SwitchyardBatch queued = attempt(itemBatch(BLUE, upsert("u1")), UUID.randomUUID(), "o1");
        long seqId = store(queued);
        assertFalse(idle(BLUE), "queued for GREEN");
        assertTrue(idle(GREEN), "R-ING-11: the other direction stays idle");

        assertTrue(store.claim(GREEN, seqId).isPresent());
        assertFalse(idle(BLUE), "in delivery");
        store.complete(seqId, DeliveryOutcome.APPLIED, null);
        assertEquals(0, store.stats(GREEN).pending() + store.stats(GREEN).inFlight());
        assertFalse(idle(BLUE), "applied, but its outcome waits for its callback");
        List<AttemptOutcome> taken = ledger.take(BLUE, 10);
        assertFalse(idle(BLUE), "the callback is on its way");
        ledger.unsent(keys(taken));
        assertFalse(idle(BLUE), "the callback failed and waits again");
        ledger.acknowledged(keys(ledger.take(BLUE, 10)));
        assertTrue(idle(BLUE), "the source stored the outcome");
        assertEquals(store.queueId(GREEN), store.direction(BLUE).queueId(), "R-ING-8: the queue toward the source's peer");

        spillGreen();
        SwitchyardBatch parked = attempt(itemBatch(GREEN, upsert("u2")), UUID.randomUUID(), "o2");
        assertTrue(store.store(parked, 1, FROM_BEHIND, false).parked());
        assertFalse(idle(GREEN), "a parked key waits for its resync");
        assertFalse(idle(BLUE), "GREEN's spill holds BLUE's batches");
        catchUpGreen();
        assertTrue(idle(BLUE), "delivered without attempts, nothing of BLUE is left");
        assertFalse(idle(GREEN), "the key stays parked after GREEN caught up");
    }

    static Failure failure(String obligation, UUID group, String reason) {
        return new Failure(obligation, group, false, reason);
    }

    @Test
    void anAttemptIsConfirmedAsAWholeOnceEveryItemIsAppliedOrSuperseded() {
        UUID g = UUID.randomUUID();
        SwitchyardBatch mixed = attempt(itemBatch(GREEN, upsert("u1"), sync("s1", "u1", false)), g, "o1", "o2");
        store(mixed);
        store(itemBatch(BLUE, new SessionLogout("s1", "u1")));

        assertEquals(Set.of("o1"), ledger.unresolved(key(mixed)), "BLUE's logout superseded the snapshot queued for it");
        assertEquals(List.of(), ledger.drain(), "no confirmation while an item is pending");
        deliver(BLUE);

        List<AttemptOutcome> outcomes = ledger.drain();
        assertEquals(1, outcomes.size());
        assertTrue(outcomes.getFirst().confirmed());
        assertEquals(key(mixed), outcomes.getFirst().attempt());
    }

    @Test
    void admitsAnAttemptWhileTrackedOrWaitingForItsCallbackButNotAFailedObligationAnotherAttemptOrAPurgedQueue() {
        UUID g = UUID.randomUUID();
        SwitchyardBatch applied = attempt(itemBatch(BLUE, upsert("u1"), upsert("u2")), g, "o1", "o2");
        store(applied);
        AttemptKey other = new AttemptKey(BLUE, applied.realm(), applied.recordingEpoch(), UUID.randomUUID());
        assertTrue(ledger.admitted(key(applied), "o1"), "queued");
        assertFalse(ledger.admitted(other, "o1"), "another attempt of the obligation");
        assertFalse(ledger.admitted(new AttemptKey(BLUE, applied.realm(), "epoch-2", applied.attemptId()), "o1"), "another epoch");

        deliver(GREEN);
        assertTrue(ledger.admitted(key(applied), "o1"), "a delayed positive outcome: applied, its callback not yet stored");
        ledger.acknowledged(keys(ledger.take(BLUE, 10)));
        assertFalse(ledger.admitted(key(applied), "o1"), "the source stored the outcome, so it no longer blocks on it");

        SwitchyardBatch failed = attempt(itemBatch(BLUE, upsert("u3"), upsert("u4")), g, "o3", "o4");
        store(failed);
        ledger.fail(List.of(new OutcomeLedger.Ref(key(failed), g, "o3")), "expired");
        assertFalse(ledger.admitted(key(failed), "o3"), "R-DLV-32: a failed obligation");
        assertTrue(ledger.admitted(key(failed), "o4"), "the attempt's other obligation is still queued");
        ledger.fail(List.of(new OutcomeLedger.Ref(key(failed), g, "o4")), "expired");
        assertFalse(ledger.admitted(key(failed), "o3"), "settled negative, waiting for its callback");
        assertFalse(ledger.admitted(key(failed), "o4"));

        SwitchyardBatch purged = attempt(itemBatch(BLUE, upsert("u5")), g, "o5");
        store(purged);
        ledger.abandon(GREEN);
        assertFalse(ledger.admitted(key(purged), "o5"), "a purge abandons what the old incarnation admitted");
    }

    // R-DLV-33
    @Test
    void anEndedEpochForgetsItsAttemptsWithoutAnOutcomeAndKeepsThoseOfTheEstablishedOne() {
        SwitchyardBatch ended = attempt(itemBatch(BLUE, upsert("u1")), UUID.randomUUID(), "o1");
        store(ended);
        store.claimNext(GREEN, 10);
        SwitchyardBatch kept = InMemoryEventStoreTest.inEpoch(attempt(itemBatch(GREEN, upsert("u2")), UUID.randomUUID(), "o2"), "epoch-2");
        store(kept);
        assertEquals(1, ledger.slotsHeld(BLUE));

        store.followEpoch("epoch-2");

        assertFalse(ledger.admitted(key(ended), "o1"), "the source cleared it when the epoch ended");
        assertEquals(0, ledger.slotsHeld(BLUE), "its slot is free");
        assertTrue(ledger.admitted(key(kept), "o2"));
        assertEquals(List.of(), ledger.drain(), "no outcome for what the epoch's end cleared");
    }

    @Test
    void aFullySupersededAttemptSettlesWithoutDeliveryWhileAFullyParkedOneStaysPending() {
        store(itemBatch(GREEN, new SessionLogout("s1", "u1")));
        UUID g = UUID.randomUUID();
        SwitchyardBatch superseded = attempt(itemBatch(BLUE, sync("s1", "u1", false)), g, "o1");
        assertTrue(store.store(superseded, 10, Limits.inMemory(Long.MAX_VALUE), false).parked(), "nothing left to deliver");

        AttemptOutcome outcome = ledger.drain().getFirst();
        assertTrue(outcome.confirmed(), "R-PRX-84: a fully superseded attempt is confirmed");

        spillGreen();
        UUID p = UUID.randomUUID();
        SwitchyardBatch parked = attempt(itemBatch(GREEN, upsert("u2")), p, "o2");
        assertTrue(store.store(parked, 1, FROM_BEHIND, false).parked(), "nothing left to deliver either");
        assertEquals(List.of(), ledger.drain(), "R-PRX-84: an empty delivery list alone never confirms pending work");
        assertEquals(Set.of("o2"), ledger.unresolved(key(parked)));
    }

    @Test
    void aParkedItemWithholdsTheAttemptUntilItsSeparateResyncIsApplied() {
        spillGreen();
        UUID g = UUID.randomUUID();
        SwitchyardBatch split = attempt(itemBatch(GREEN, upsert("u1"), new SessionLogout("s2", "u2")), g, "o1", "o2");
        store.store(split, 1, FROM_BEHIND, false).seqIdOrThrow();

        catchUpGreen();
        assertEquals(Set.of("o1", "o2"), ledger.unresolved(key(split)), "the echo of the logout to GREEN is not the original");
        deliver(BLUE);
        assertEquals(Set.of("o1"), ledger.unresolved(key(split)), "the forwarded logout is applied");
        assertEquals(List.of(), ledger.drain(), "the parked snapshot withholds the attempt");

        List<ParkedKey> keys = List.of(new ParkedKey("realm", "u1", null));
        store.expectResync(GREEN, keys);
        long resync = store.store(resync(itemBatch(GREEN, upsert("u1"))), 1, FROM_SERVED, false).seqIdOrThrow();
        store.resyncAnswered(GREEN, keys);
        assertEquals(List.of(), ledger.drain(), "a queued resync is not yet applied");
        assertTrue(store.claim(BLUE, resync).isPresent());
        store.complete(resync, DeliveryOutcome.APPLIED, null);

        assertTrue(ledger.drain().getFirst().confirmed());
    }

    @Test
    void aFailedParkedResyncFailsOnlyItsObligationsAndLeavesTheAttemptUnconfirmed() {
        spillGreen();
        UUID g = UUID.randomUUID();
        UUID h = UUID.randomUUID();
        SwitchyardBatch first = attempt(itemBatch(GREEN, upsert("u1"), new SessionLogout("s2", "u2")), g, "o1", "o2");
        SwitchyardBatch other = attempt(itemBatch(GREEN, sync("s3", "u3", false)), h, "o3");
        store.store(first, 1, FROM_BEHIND, false).seqIdOrThrow();
        store.store(other, 1, FROM_BEHIND, false);
        catchUpGreen();
        deliver(BLUE);

        List<ParkedKey> keys = List.of(new ParkedKey("realm", "u1", null));
        store.expectResync(GREEN, keys);
        store.resyncAnswered(GREEN, keys);

        AttemptOutcome outcome = ledger.drain().getFirst();
        assertFalse(outcome.confirmed(), "R-TST-36: the original attempt stays unconfirmed");
        assertEquals(List.of(failure("o1", g, "no resync")), outcome.failures(), "only the failed resync's obligation, with its group and reason");
        assertEquals(Set.of("o3"), ledger.unresolved(key(other)), "another parked key is unaffected");

        List<ParkedKey> session = List.of(new ParkedKey("realm", "u3", "s3"));
        store.expectResync(GREEN, session);
        long resync = store.store(resync(itemBatch(GREEN, new SessionLogout("s3", null))), 1, FROM_SERVED, false).seqIdOrThrow();
        store.resyncAnswered(GREEN, session);
        assertTrue(store.claim(BLUE, resync).isPresent());
        store.complete(resync, DeliveryOutcome.APPLIED, null);
        assertTrue(ledger.drain().getFirst().confirmed(), "an ended session comes back as its logout, matched by the session alone");
    }

    @Test
    void identityAndOutcomesSurviveTheSpill() {
        List<SwitchyardBatch> attempts = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            SwitchyardBatch b = attempt(itemBatch(BLUE, upsert("u" + i)), UUID.randomUUID(), "o" + i);
            attempts.add(b);
            store.store(b, 100, THREE, false).seqIdOrThrow();
        }
        assertTrue(store.behindSpill(GREEN), "two of them spill");

        catchUpGreen();

        List<AttemptOutcome> outcomes = ledger.drain();
        assertEquals(5, outcomes.size());
        for (int i = 0; i < 5; i++) {
            SwitchyardBatch b = attempts.get(i);
            AttemptOutcome outcome = outcomes.get(i);
            assertEquals(key(b), outcome.attempt(), "the read-back keeps source, realm, epoch and attempt");
            assertTrue(outcome.confirmed());
        }
    }

    @Test
    void aFailedDeliveryIsNegativeAndAPurgeAbandonsWithoutAnOutcome() {
        UUID f = UUID.randomUUID();
        SwitchyardBatch failing = attempt(itemBatch(BLUE, upsert("u1")), f, "o1");
        long seqId = store(failing);
        assertTrue(store.claim(GREEN, seqId).isPresent());
        store.complete(seqId, DeliveryOutcome.FAILED, "HTTP 500");
        AttemptOutcome failed = ledger.drain().getFirst();
        assertEquals(List.of(failure("o1", f, "delivery failed")), failed.failures());

        UUID p = UUID.randomUUID();
        SwitchyardBatch purged = attempt(itemBatch(BLUE, upsert("u2")), p, "o2");
        store(purged);
        store.purge(GREEN);

        assertEquals(List.of(), ledger.drain(), "purge is not supersession");
        assertEquals(Set.of(), ledger.unresolved(key(purged)), "the source sends the purged work again");
    }

    @Test
    void anUnprotectedBatchAndAnEchoAreNotTracked() {
        store(batch(BLUE, "u1"));
        deliver(GREEN);
        assertEquals(List.of(), ledger.drain());
    }

    private static List<Long> seqIds(List<QueuedBatch> claimed) {
        return claimed.stream().map(QueuedBatch::seqId).toList();
    }

    private static List<AttemptKey> keys(List<AttemptOutcome> outcomes) {
        return outcomes.stream().map(AttemptOutcome::attempt).toList();
    }

    private static SwitchyardBatch inRealm(String realm, SwitchyardBatch b) {
        return new SwitchyardBatch(b.schemaVersion(), b.batchId(), b.sourceCluster(), b.sourceVersion(), b.keyId(), realm, b.createdAt(), b.userIds(),
                b.sessionIds(), b.singleUseKeys(), b.items(), b.resync(), b.unguarded(), b.recordingEpoch(), b.attemptId());
    }

    /** The ledger with a window of {@code capacity} slots, for the batches stored from now on. */
    private OutcomeLedger window(int capacity) {
        OutcomeLedger small = new OutcomeLedger(capacity);
        store.trackOutcomes(small);
        return small;
    }

    /** R-DLV-31: a full window pauses its direction's attempts only; echoes, resyncs and the other direction go on, and the acknowledgement resumes it. */
    @Test
    void aFullWindowPausesOnlyTheAttemptsOfItsDirectionUntilTheSourceAcknowledges() {
        OutcomeLedger small = window(1);
        List<ClusterName> freed = new ArrayList<>();
        small.onSlotFreed(freed::add);
        SwitchyardBatch first = attempt(itemBatch(GREEN, upsert("u1")), UUID.randomUUID(), "o1");
        SwitchyardBatch second = attempt(itemBatch(GREEN, upsert("u2")), UUID.randomUUID(), "o2");
        long a = store(first);
        long b = store(second);
        long echo = store(itemBatch(GREEN, upsert("u3")));
        long resynced = store(resync(itemBatch(GREEN, upsert("u4"))));
        long other = store(attempt(itemBatch(BLUE, upsert("u5")), UUID.randomUUID(), "o5"));
        for (int i = 0; i < 5; i++) {
            assertTrue(store.store(attempt(itemBatch(GREEN, upsert("q" + i)), UUID.randomUUID(), "q" + i), 10, Limits.inMemory(Long.MAX_VALUE), false).accepted(),
                    "the window bounds the outcomes, not the queue");
        }

        assertEquals(List.of(a, echo, resynced), seqIds(store.claimNext(BLUE, 3)), "the second attempt waits for a slot, the batches behind it pass");
        assertEquals(List.of(other), seqIds(store.claimNext(GREEN, 10)), "the other direction has its own window");
        assertTrue(store.claim(BLUE, b).isEmpty());
        store.complete(a, DeliveryOutcome.APPLIED, null);
        assertEquals(List.of(), store.claimNext(BLUE, 10), "the slot stays held until the source acknowledged the outcome");

        List<AttemptOutcome> taken = small.take(GREEN, 10);
        assertEquals(List.of(key(first)), keys(taken));
        small.unsent(keys(taken));
        assertEquals(List.of(), store.claimNext(BLUE, 10), "a callback that did not reach the source frees nothing");
        small.acknowledged(keys(small.take(GREEN, 10)));

        assertEquals(List.of(BLUE), freed);
        assertEquals(List.of(b), seqIds(store.claimNext(BLUE, 10)));
    }

    /** R-DLV-31: an attempt that a logout superseded while queued settles without a slot and waits in memory for one, counted against the queue. */
    @Test
    void anAttemptSupersededWhileQueuedWaitsForASlotAndCountsAgainstTheQueue() {
        OutcomeLedger small = window(1);
        long held = store(attempt(itemBatch(GREEN, upsert("u1")), UUID.randomUUID(), "o1"));
        store.claimNext(BLUE, 10);
        SwitchyardBatch gone = attempt(itemBatch(GREEN, sync("s2", "u2", false)), UUID.randomUUID(), "o2");
        store(gone);
        store(itemBatch(BLUE, new SessionLogout("s2", "u2")));

        assertEquals(1, small.unslotted(GREEN));
        assertEquals(10 + InMemoryEventStore.UNSLOTTED_BYTES, store.stats(BLUE).openBytes(), "the claimed batch and the outcome waiting for a slot");
        store.complete(held, DeliveryOutcome.APPLIED, null);
        small.acknowledged(keys(small.take(GREEN, 10)));

        assertEquals(0, small.unslotted(GREEN));
        assertEquals(0, store.stats(BLUE).openBytes());
        List<AttemptOutcome> promoted = small.take(GREEN, 10);
        assertEquals(List.of(key(gone)), keys(promoted));
        assertTrue(promoted.getFirst().confirmed());
    }

    /** R-DLV-30, R-DLV-31: a batch that parks an item takes its slot at admission, and is refused with nothing parked when none is free. */
    @Test
    void aBatchThatParksTakesItsSlotAtAdmissionOrIsRefused() {
        OutcomeLedger small = window(1);
        spillGreen();
        long held = store(attempt(itemBatch(GREEN, upsert("u1")), UUID.randomUUID(), "o1"));
        store.claimNext(BLUE, 10);
        SwitchyardBatch parks = attempt(itemBatch(GREEN, upsert("u2")), UUID.randomUUID(), "o2");

        Stored refused = store.store(parks, 10, FROM_BEHIND, false);
        assertEquals(Rejection.OUTCOMES_FULL, refused.rejection());
        assertEquals(0, store.stats(GREEN).parkedKeys());
        assertEquals(Set.of(), small.unresolved(key(parks)));

        store.complete(held, DeliveryOutcome.APPLIED, null);
        small.acknowledged(keys(small.take(GREEN, 10)));
        Stored parked = store.store(parks, 10, FROM_BEHIND, false);
        assertTrue(parked.parked());
        assertTrue(parked.withheld(), "the source learns of a parked item only by the callback");
        assertEquals(1, small.slotsHeld(GREEN));
        assertEquals(Set.of("o2"), small.unresolved(key(parks)));
    }

    /** R-DLV-32: a failed attempt stays negative and pending until the source acknowledged its callback. */
    @Test
    void aFailedAttemptIsPendingUntilTheSourceAcknowledgesIt() {
        long failed = store(attempt(itemBatch(GREEN, upsert("u1")), UUID.randomUUID(), "o1"));
        store.claimNext(BLUE, 10);
        store.complete(failed, DeliveryOutcome.FAILED, "HTTP 422");

        assertEquals(1, ledger.negativePending(GREEN));
        assertEquals(0, ledger.negativePending(BLUE));
        ledger.unsent(keys(ledger.take(GREEN, 10)));
        assertEquals(1, ledger.negativePending(GREEN), "a callback that did not reach the source leaves it pending");
        ledger.acknowledged(keys(ledger.take(GREEN, 10)));
        assertEquals(0, ledger.negativePending(GREEN));
        assertEquals(0, ledger.slotsHeld(GREEN));
    }

    /** R-DLV-31: the answer to the dispatch told the source, so the outcome needs no callback and frees its slot. */
    @Test
    void aDirectAnswerDiscardsTheOutcomeAndFreesItsSlot() {
        SwitchyardBatch direct = attempt(itemBatch(GREEN, upsert("u1")), UUID.randomUUID(), "o1");
        long seqId = store(direct);
        assertTrue(store.claim(BLUE, seqId).isPresent());
        store.complete(seqId, DeliveryOutcome.APPLIED, null);
        assertEquals(1, ledger.slotsHeld(GREEN));

        store.answeredDirectly(direct);

        assertEquals(0, ledger.slotsHeld(GREEN));
        assertEquals(List.of(), ledger.take(GREEN, 10));
    }

    /** R-DLV-28: one callback reports the attempts of one realm and recording epoch, the oldest first. */
    @Test
    void aCallbackTakesTheOutcomesOfOneRealmAtATime() {
        SwitchyardBatch r1 = inRealm("r1", attempt(itemBatch(GREEN, upsert("u1")), UUID.randomUUID(), "o1"));
        SwitchyardBatch r2 = inRealm("r2", attempt(itemBatch(GREEN, upsert("u2")), UUID.randomUUID(), "o2"));
        SwitchyardBatch r1Again = inRealm("r1", attempt(itemBatch(GREEN, upsert("u3")), UUID.randomUUID(), "o3"));
        store(r1);
        store(r2);
        store(r1Again);
        deliver(BLUE);

        assertEquals(List.of(key(r1), key(r1Again)), keys(ledger.take(GREEN, 10)));
        assertEquals(List.of(key(r2)), keys(ledger.take(GREEN, 10)));
        assertEquals(List.of(), ledger.take(GREEN, 10));
    }

    /** R-PRX-79, R-DLV-32: a spill write failure's outcome waits in a reserve outside the window, which the writer's hand-offs bound. */
    @Test
    void aSpillWriteFailureWaitsOutsideTheWindowWithinTheHandOffs() {
        OutcomeLedger small = window(1);
        store.maxHandoffs = 2;
        store.channelWrite = (channel, buffer, position) -> {
            throw new IOException("No space left on device");
        };
        for (int i = 0; i < 3; i++) {
            assertTrue(store.store(attempt(itemBatch(GREEN, upsert("m" + i)), UUID.randomUUID(), "m" + i), 100, THREE, false).accepted());
        }
        store.claimNext(BLUE, 1);
        assertEquals(1, small.slotsHeld(GREEN), "the window is full");

        for (int i = 0; i < 2; i++) {
            assertTrue(store.store(attempt(itemBatch(GREEN, upsert("s" + i)), UUID.randomUUID(), "s" + i), 100, THREE, false).accepted());
            int failures = i + 1;
            Awaitility.await().pollInterval(Duration.ofMillis(1)).until(() -> small.spillFailuresHeld(GREEN) == failures);
        }
        assertEquals(Rejection.WRITER_BEHIND, store.store(attempt(itemBatch(GREEN, upsert("s2")), UUID.randomUUID(), "s2"), 100, THREE, false).rejection(),
                "the failures held count as the writer's hand-offs");
        assertEquals(2, small.negativePending(GREEN));

        List<AttemptOutcome> failed = small.take(GREEN, 10);
        assertTrue(failed.stream().flatMap(outcome -> outcome.failures().stream()).allMatch(f -> f.retry() && f.reason().equals("spill write failed")),
                "the source sends a failed write again (R-SPI-113): " + failed);
        small.acknowledged(keys(failed));
        assertEquals(0, small.spillFailuresHeld(GREEN));
        assertEquals(1, small.slotsHeld(GREEN), "the reserve held no slot");
    }
}
