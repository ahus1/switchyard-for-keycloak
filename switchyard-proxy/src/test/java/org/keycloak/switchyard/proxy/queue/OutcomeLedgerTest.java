// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.batch;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.itemBatch;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.sync;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.upsert;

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
import org.keycloak.switchyard.common.ObligationOutcomes.Disposition;
import org.keycloak.switchyard.common.ObligationOutcomes.Entry;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.proxy.common.QueuedBatch;
import org.keycloak.switchyard.proxy.ingestion.InMemorySequencer;
import org.keycloak.switchyard.proxy.queue.OutcomeLedger.GroupKey;
import org.keycloak.switchyard.proxy.queue.OutcomeLedger.GroupOutcome;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore.Limits;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore.ParkedKey;

/**
 * The original items of a group through queueing, suppression, spill, parking, echo and the separate resync of parked keys (R-DLV-26, R-DLV-27, R-DLV-30,
 * R-PRX-84, R-TST-32, R-TST-36).
 */
class OutcomeLedgerTest {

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
    static SwitchyardBatch attempt(SwitchyardBatch b, UUID group, String... obligations) {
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

    static GroupKey key(SwitchyardBatch attempt, UUID group) {
        return new GroupKey(attempt.sourceCluster(), attempt.realm(), attempt.recordingEpoch(), group, attempt.attemptId());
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

    private static Entry entry(String obligation, Disposition disposition) {
        return new Entry(obligation, disposition);
    }

    @Test
    void aGroupIsConfirmedAsAWholeOnceEveryItemIsAppliedOrSuperseded() {
        UUID g = UUID.randomUUID();
        SwitchyardBatch mixed = attempt(itemBatch(GREEN, upsert("u1"), sync("s1", "u1", false)), g, "o1", "o2");
        store(mixed);
        store(itemBatch(BLUE, new SessionLogout("s1", "u1")));

        assertEquals(Set.of("o1"), ledger.unresolved(key(mixed, g)), "BLUE's logout superseded the snapshot queued for it");
        assertEquals(List.of(), ledger.drain(), "no confirmation while an item is pending");
        deliver(BLUE);

        List<GroupOutcome> outcomes = ledger.drain();
        assertEquals(1, outcomes.size());
        assertTrue(outcomes.getFirst().confirmed());
        assertEquals(List.of(entry("o2", Disposition.SUPERSEDED), entry("o1", Disposition.APPLIED)), outcomes.getFirst().outcomes());
    }

    @Test
    void aFullySupersededGroupSettlesWithoutDeliveryWhileAFullyParkedOneStaysPending() {
        store(itemBatch(GREEN, new SessionLogout("s1", "u1")));
        UUID g = UUID.randomUUID();
        SwitchyardBatch superseded = attempt(itemBatch(BLUE, sync("s1", "u1", false)), g, "o1");
        assertTrue(store.store(superseded, 10, Limits.inMemory(Long.MAX_VALUE), false).parked(), "nothing left to deliver");

        GroupOutcome outcome = ledger.drain().getFirst();
        assertTrue(outcome.confirmed(), "R-PRX-84: a fully superseded group is confirmed");
        assertEquals(List.of(entry("o1", Disposition.SUPERSEDED)), outcome.outcomes());

        spillGreen();
        UUID p = UUID.randomUUID();
        SwitchyardBatch parked = attempt(itemBatch(GREEN, upsert("u2")), p, "o2");
        assertTrue(store.store(parked, 1, FROM_BEHIND, false).parked(), "nothing left to deliver either");
        assertEquals(List.of(), ledger.drain(), "R-PRX-84: an empty delivery list alone never confirms pending work");
        assertEquals(Set.of("o2"), ledger.unresolved(key(parked, p)));
    }

    @Test
    void aParkedItemWithholdsTheGroupUntilItsSeparateResyncIsApplied() {
        spillGreen();
        UUID g = UUID.randomUUID();
        SwitchyardBatch split = attempt(itemBatch(GREEN, upsert("u1"), new SessionLogout("s2", "u2")), g, "o1", "o2");
        store.store(split, 1, FROM_BEHIND, false).seqIdOrThrow();

        catchUpGreen();
        assertEquals(Set.of("o1", "o2"), ledger.unresolved(key(split, g)), "the echo of the logout to GREEN is not the original");
        deliver(BLUE);
        assertEquals(Set.of("o1"), ledger.unresolved(key(split, g)), "the forwarded logout is applied");
        assertEquals(List.of(), ledger.drain(), "the parked snapshot withholds the group");

        List<ParkedKey> keys = List.of(new ParkedKey("realm", "u1", null));
        store.expectResync(GREEN, keys);
        long resync = store.store(resync(itemBatch(GREEN, upsert("u1"))), 1, FROM_SERVED, false).seqIdOrThrow();
        store.resyncAnswered(GREEN, keys);
        assertEquals(List.of(), ledger.drain(), "a queued resync is not yet applied");
        assertTrue(store.claim(BLUE, resync).isPresent());
        store.complete(resync, DeliveryOutcome.APPLIED, null);

        GroupOutcome outcome = ledger.drain().getFirst();
        assertTrue(outcome.confirmed());
        assertEquals(List.of(entry("o2", Disposition.APPLIED), entry("o1", Disposition.APPLIED)), outcome.outcomes());
    }

    @Test
    void aFailedParkedResyncFailsOnlyItsObligationsAndLeavesTheGroupUnconfirmed() {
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

        GroupOutcome outcome = ledger.drain().getFirst();
        assertTrue(outcome.settled());
        assertFalse(outcome.confirmed(), "R-TST-36: the original group stays unconfirmed");
        assertEquals(List.of(entry("o2", Disposition.APPLIED), entry("o1", Disposition.FAILED)), outcome.outcomes(),
                "the failed resync's obligation, with its delivered sibling");
        assertEquals(Set.of("o3"), ledger.unresolved(key(other, h)), "another parked key is unaffected");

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

        List<GroupOutcome> outcomes = ledger.drain();
        assertEquals(5, outcomes.size());
        for (int i = 0; i < 5; i++) {
            SwitchyardBatch b = attempts.get(i);
            GroupOutcome outcome = outcomes.get(i);
            assertEquals(key(b, b.items().getFirst().groupId()), outcome.group(), "the read-back keeps source, group and attempt");
            assertTrue(outcome.confirmed());
            assertEquals(List.of(entry("o" + i, Disposition.APPLIED)), outcome.outcomes());
        }
    }

    @Test
    void aFailedDeliveryIsNegativeAndAPurgeAbandonsWithoutAnOutcome() {
        UUID f = UUID.randomUUID();
        SwitchyardBatch failing = attempt(itemBatch(BLUE, upsert("u1")), f, "o1");
        long seqId = store(failing);
        assertTrue(store.claim(GREEN, seqId).isPresent());
        store.complete(seqId, DeliveryOutcome.FAILED, "HTTP 500");
        GroupOutcome failed = ledger.drain().getFirst();
        assertFalse(failed.confirmed());
        assertEquals(List.of(entry("o1", Disposition.FAILED)), failed.outcomes());

        UUID p = UUID.randomUUID();
        SwitchyardBatch purged = attempt(itemBatch(BLUE, upsert("u2")), p, "o2");
        store(purged);
        store.purge(GREEN);

        assertEquals(List.of(), ledger.drain(), "purge is not supersession");
        assertEquals(Set.of(), ledger.unresolved(key(purged, p)), "the source sends the purged work again");
    }

    @Test
    void anUnprotectedBatchAndAnEchoAreNotTracked() {
        store(batch(BLUE, "u1"));
        deliver(GREEN);
        assertEquals(List.of(), ledger.drain());
    }
}
