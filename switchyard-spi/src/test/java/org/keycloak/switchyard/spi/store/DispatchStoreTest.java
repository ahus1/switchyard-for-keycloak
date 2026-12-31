// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.OptimisticLockException;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ApplyAnswer;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CrossingChange;
import org.keycloak.switchyard.common.OutboxEntryView;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.common.SingleUseRemove;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.spi.outbox.OutboxEntries;
import org.keycloak.switchyard.spi.outbox.OwnerKeys;
import org.keycloak.switchyard.spi.store.DispatchStore.Claim;
import org.keycloak.switchyard.spi.store.DispatchStore.ClaimResult;
import org.keycloak.switchyard.spi.store.DispatchStore.Disposition;
import org.keycloak.switchyard.spi.store.DispatchStore.Entry;
import org.keycloak.switchyard.spi.store.DispatchStore.NewObligation;
import org.keycloak.switchyard.spi.store.DispatchStore.Refusal;
import org.switchyardforkeycloak.spi.store.Buckets;
import org.switchyardforkeycloak.spi.store.DispatchState;
import org.switchyardforkeycloak.spi.store.SwitchyardDispatchEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardListedAttemptEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardObligationEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardOwnerEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardReceiptEntity;

/** Records, scans and claims scheduling groups on the changelog's schema in H2; {@code DispatchClaimIT} races claims on PostgreSQL. */
class DispatchStoreTest {

    private static final ClusterName SOURCE = ClusterName.BLUE;
    private static final String EPOCH = "epoch-1";
    private static final long NOW = 1_000_000;
    private static final long FENCE = NOW + 5_000;
    private static final long REFRESH = 60_000;

    private Connection keepAlive;
    private SessionFactory factory;

    @BeforeEach
    void open() throws Exception {
        String url = "jdbc:h2:mem:dispatch-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        keepAlive = DriverManager.getConnection(url);
        var database = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(keepAlive));
        database.setDatabaseChangeLogTableName("DATABASECHANGELOG_SWITCHYARD");
        database.setDatabaseChangeLogLockTableName("DATABASECHANGELOGLOCK_SWITCHYARD");
        new Liquibase(SwitchyardJpaEntityProviderFactory.CHANGELOG, new ClassLoaderResourceAccessor(), database).update("");
        Configuration configuration = new Configuration().setProperty("hibernate.connection.url", url);
        SwitchyardJpaEntityProviderFactory.ENTITIES.forEach(configuration::addAnnotatedClass);
        factory = configuration.buildSessionFactory();
    }

    @AfterEach
    void close() throws Exception {
        factory.close();
        keepAlive.close();
    }

    @Test
    void recordInsertsObligationsOwnersAndOneDueDispatchRow() {
        String group = group(List.of(obligation("user:u1", null), obligation("session:s1", "user:u1")), NOW);

        inTransaction(em -> {
            SwitchyardDispatchEntity dispatch = em.find(SwitchyardDispatchEntity.class, group);
            assertEquals(DispatchState.PENDING, dispatch.getState());
            assertEquals(Buckets.of(group), dispatch.getBucket());
            assertEquals(NOW, dispatch.getDueAt());
            List<SwitchyardObligationEntity> obligations = em.createQuery("SELECT b FROM SwitchyardObligationEntity b WHERE b.groupId = :g"
                    + " ORDER BY b.groupPosition", SwitchyardObligationEntity.class).setParameter("g", group).getResultList();
            assertEquals(List.of(0, 1), obligations.stream().map(SwitchyardObligationEntity::getGroupPosition).toList());
            assertEquals(3L, em.createQuery("SELECT COUNT(o) FROM SwitchyardOwnerEntity o", Long.class).getSingleResult());
            return null;
        });
    }

    @Test
    void ownObligationsFindTheSourcesObligationsOfTheKindsByOwnerOrContainerInTheEpochWithTheirDeadLetters() {
        String dead = UUID.randomUUID().toString();
        inTransaction(em -> {
            DispatchStore.record(em, SOURCE, EPOCH, UUID.randomUUID().toString(), List.of(logout("session:s1", "realm", "mine"),
                    logout("session:s2", "realm", "other session"), logout("session:s1", "other", "other realm")), NOW, NOW);
            DispatchStore.record(em, SOURCE, "epoch-0", UUID.randomUUID().toString(), List.of(logout("session:s1", "realm", "older epoch")), NOW, NOW);
            DispatchStore.record(em, ClusterName.GREEN, EPOCH, UUID.randomUUID().toString(), List.of(logout("session:s1", "realm", "clone")), NOW, NOW);
            DispatchStore.record(em, SOURCE, EPOCH, dead, List.of(new NewObligation(UUID.randomUUID().toString(), "realm",
                    "SESSION_SYNC", "session:s1", "user:u1", "sync", null)), NOW, NOW);
            em.find(SwitchyardDispatchEntity.class, dead).setState(DispatchState.DEAD_LETTER);
            return null;
        });

        List<DispatchStore.OwnObligation> logouts = inTransaction(em -> DispatchStore.ownObligations(em, SOURCE, EPOCH, Set.of("session:s1"),
                Set.of("SESSION_LOGOUT")));
        assertEquals(Set.of("mine", "other realm"), Set.copyOf(logouts.stream().map(DispatchStore.OwnObligation::sealedItem).toList()));
        assertTrue(logouts.stream().noneMatch(DispatchStore.OwnObligation::deadLetter));
        List<DispatchStore.OwnObligation> syncs = inTransaction(em -> DispatchStore.ownObligations(em, SOURCE, EPOCH, Set.of("user:u1"),
                Set.of("SESSION_SYNC")));
        assertEquals(1, syncs.size(), "the logouts that the user contains are of another kind");
        assertEquals("user:u1", syncs.get(0).ownerKey());
        assertTrue(syncs.get(0).deadLetter());
    }

    @Test
    void dueScanSkipsLaterWorkOtherEpochsAndWrapsAroundTheBuckets() {
        String due = group(List.of(obligation("user:a", null)), NOW);
        String later = group(List.of(obligation("user:b", null)), NOW + 1);
        inTransaction(em -> {
            DispatchStore.record(em, SOURCE, "epoch-0", UUID.randomUUID().toString(), List.of(obligation("user:c", null)), NOW, NOW);
            DispatchStore.record(em, ClusterName.GREEN, EPOCH, UUID.randomUUID().toString(), List.of(obligation("user:d", null)), NOW, NOW);
            return null;
        });

        for (int start = 0; start < Buckets.COUNT; start += 7) {
            int from = start;
            assertEquals(List.of(due), inTransaction(em -> DispatchStore.due(em, SOURCE, EPOCH, from, NOW, 10)));
        }
        assertEquals(Set.of(due, later), Set.copyOf(inTransaction(em -> DispatchStore.due(em, SOURCE, EPOCH, 0, NOW + 1, 10))));
        assertEquals(1, inTransaction(em -> DispatchStore.due(em, SOURCE, EPOCH, 0, NOW + 1, 1)).size());
    }

    @Test
    void candidatesCarryTheirBucketAndEveryOwnerTheirObligationsTouch() {
        String session = group(List.of(obligation("session:s1", "user:u1"), obligation("user:u2", null)), NOW);
        group(List.of(obligation("user:u3", null)), NOW + 1);

        List<DispatchStore.Candidate> candidates = inTransaction(em -> DispatchStore.candidates(em, SOURCE, EPOCH, 0, NOW, 10));

        assertEquals(List.of(new DispatchStore.Candidate(session, Buckets.of(session), Set.of("session:s1", "user:u1", "user:u2"))), candidates);
    }

    @Test
    void claimTakesDueGroupsSharingAnOwnerAndReservesThemDurably() {
        String user = group(List.of(obligation("user:u1", null)), NOW);
        String session = group(List.of(obligation("session:s1", "user:u1")), NOW);
        String later = group(List.of(obligation("user:u1", null)), NOW + 10);
        String unrelated = group(List.of(obligation("user:u2", null)), NOW);

        Claim claim = claim(session).claim();

        assertEquals(sorted(user, session), claim.groupIds());
        assertEquals(Set.of("user:u1", "session:s1"), claim.owners());
        inTransaction(em -> {
            for (String id : claim.groupIds()) {
                SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, id);
                assertEquals(DispatchState.RESERVED, row.getState());
                assertEquals(claim.attemptId(), row.getAttemptId());
                assertEquals(CaptureRoute.DIRECT, row.getRoute());
                assertEquals(FENCE, row.getRetryFence());
                assertEquals(FENCE, row.getDueAt());
            }
            assertEquals(DispatchState.PENDING, em.find(SwitchyardDispatchEntity.class, later).getState());
            assertEquals(DispatchState.PENDING, em.find(SwitchyardDispatchEntity.class, unrelated).getState());
            return null;
        });
        assertEquals(Refusal.NOT_DUE, claim(user).refusal(), "a reservation is not reclaimed before its fence");
        assertEquals(List.of(unrelated), inTransaction(em -> DispatchStore.due(em, SOURCE, EPOCH, 0, NOW, 10)));
    }

    @Test
    void claimHonoursItsLimit() {
        String first = group(List.of(obligation("user:u1", null)), NOW);
        for (int i = 0; i < 5; i++) {
            group(List.of(obligation("user:u1", null)), NOW);
        }

        Claim claim = inTransaction(em -> DispatchStore.claim(em, first, SOURCE, EPOCH, NOW, FENCE, CaptureRoute.DIRECT, null, 3)).claim();

        assertEquals(3, claim.groupIds().size());
        assertTrue(claim.groupIds().contains(first));
    }

    @Test
    void anAttemptInFlightBlocksTheWholeGroupButNotUnrelatedWork() {
        String sent = group(List.of(obligation("user:u1", null)), NOW);
        Claim inFlight = claim(sent).claim();
        assertTrue(test(em -> DispatchStore.markInFlight(em, inFlight)));
        String both = group(List.of(obligation("user:u1", null), obligation("user:u2", null)), NOW);
        String sharing = group(List.of(obligation("user:u2", null), obligation("user:u3", null)), NOW);
        String unrelated = group(List.of(obligation("user:u3", null)), NOW + 1);

        assertEquals(Refusal.BLOCKED, claim(both).refusal());
        inTransaction(em -> {
            assertEquals(DispatchState.PENDING, em.find(SwitchyardDispatchEntity.class, both).getState());
            return null;
        });
        Claim claim = inTransaction(em -> DispatchStore.claim(em, sharing, SOURCE, EPOCH, NOW + 1, FENCE, CaptureRoute.DIRECT, null, 16)).claim();
        assertEquals(sorted(sharing, unrelated), claim.groupIds(), "a group that would block the claim stays behind");

        assertEquals(sorted(both, sent, sharing), claim(both, FENCE + 1).claim().groupIds(),
                "after their fences the attempts are reclaimed with the blocked group");
    }

    @Test
    void aQueuedGroupBlocksItsOwners() {
        String queued = group(List.of(obligation("user:u1", null)), NOW);
        inTransaction(em -> {
            SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, queued);
            row.setState(DispatchState.QUEUED);
            row.setDueAt(null);
            return null;
        });
        String later = group(List.of(obligation("user:u1", null)), NOW);

        assertEquals(Refusal.BLOCKED, claim(later).refusal());
    }

    /** R-SPI-121: a single-use key's later group waits for its earlier one and never joins its claim; other owners do not wait. */
    @Test
    void aSingleUseKeysLaterGroupWaitsForTheEarlierOneUntilItIsResolved() {
        String key = OwnerKeys.singleUse("device-code");
        String put = groupAt(List.of(singleUse("SINGLE_USE_PUT", key), obligation("user:u1", null)), NOW);
        String removal = groupAt(List.of(singleUse("SINGLE_USE_REMOVE", key)), NOW + 1);
        String user = groupAt(List.of(obligation("user:u1", null)), NOW + 2);

        assertEquals(Refusal.BLOCKED, claim(removal).refusal(), "a pending earlier put holds the removal back");
        Claim first = claim(put).claim();
        assertEquals(sorted(put, user), first.groupIds(), "the removal stays out of the put's claim, a group of another owner joins it");
        assertEquals(Refusal.BLOCKED, claim(removal).refusal(), "a reserved earlier put holds the removal back");

        test(em -> DispatchStore.failed(em, first.attemptId(), first.groupIds(), NOW + 10, "rejected 503", NOW, false) >= 0);
        assertEquals(Refusal.BLOCKED, claim(removal, NOW + 20).refusal(), "a refused put still holds the removal back");

        test(em -> DispatchStore.deadLettered(em, first.attemptId(), List.of(put), "rejected", NOW) >= 0);
        assertEquals(List.of(removal), claim(removal, NOW + 20).claim().groupIds(), "a dead letter holds nothing back");
    }

    /** R-SPI-124: an end that is not confirmed, also as a dead letter, holds back the later updates of what it covers, in its form. */
    @Test
    void anUnconfirmedEndHoldsBackTheLaterUpdatesOfWhatItCovers() {
        String delete = groupAt(List.of(new NewObligation(UUID.randomUUID().toString(), "realm", UserDelete.TYPE, "user:u1", null, "sealed", null)),
                NOW);
        String logout = groupAt(List.of(new NewObligation(UUID.randomUUID().toString(), "realm", SessionLogout.TYPE, OwnerKeys.session("s2"),
                OwnerKeys.user("u9"), json(SwitchyardItem.of(new SessionLogout("s2", "u9", true), null, null, "l", UUID.randomUUID())), null)), NOW);
        String user = groupAt(List.of(obligation("user:u1", null)), NOW + 1);
        String session = groupAt(List.of(sync("s1", "u1", false)), NOW + 1);
        String offline = groupAt(List.of(sync("s2", "u9", true)), NOW + 1);
        String online = groupAt(List.of(sync("s2", "u9", false)), NOW + 1);
        String other = groupAt(List.of(obligation("user:u2", null)), NOW + 1);

        assertEquals(Refusal.BLOCKED, claim(user).refusal(), "the user created again waits for the deletion");
        assertEquals(Refusal.BLOCKED, claim(session).refusal(), "a deletion covers the user's sessions");
        assertEquals(Refusal.BLOCKED, claim(offline).refusal(), "a sign-out covers its session in its form");
        assertEquals(List.of(other), claim(other).claim().groupIds());
        assertEquals(List.of(delete), claim(delete).claim().groupIds(), "the later updates do not join the end's claim");
        assertEquals(sorted(logout, online), claim(logout).claim().groupIds(), "the sync of the other form joins, the covered one does not");

        inTransaction(em -> {
            em.find(SwitchyardDispatchEntity.class, delete).setState(DispatchState.DEAD_LETTER);
            return null;
        });
        assertEquals(Refusal.BLOCKED, claim(user, FENCE + 1).refusal(), "a dead letter of an end still holds them back");
    }

    /** R-SPI-76, R-SPI-74, R-SPI-121: a parked group blocks no later send and is not outstanding, except for a later group of its single-use key. */
    @Test
    void aParkedGroupHoldsBackOnlyALaterGroupOfItsSingleUseKey() {
        String key = OwnerKeys.singleUse("code");
        String put = groupAt(List.of(singleUse(SingleUsePut.TYPE, key)), NOW);
        String parked = groupAt(List.of(obligation("user:u1", null)), NOW);
        inTransaction(em -> {
            for (String id : List.of(put, parked)) {
                SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, id);
                row.setState(DispatchState.PARKED);
                row.setDueAt(NOW + 60_000);
            }
            return null;
        });
        String removal = groupAt(List.of(singleUse(SingleUseRemove.TYPE, key)), NOW + 1);
        String later = groupAt(List.of(obligation("user:u1", null)), NOW + 1);

        assertEquals(Refusal.BLOCKED, claim(removal).refusal(), "a parked put holds its key's later removal back");
        assertEquals(List.of(later), claim(later).claim().groupIds());
        assertEquals(Set.of(), inTransaction(em -> DispatchStore.outstanding(em, SOURCE, EPOCH, Set.of("user:u1"), List.of(later))),
                "a parked group is not outstanding");
    }

    private static NewObligation sync(String sessionId, String userId, boolean offline) {
        return new NewObligation(UUID.randomUUID().toString(), "realm", SessionSync.TYPE, OwnerKeys.session(sessionId), OwnerKeys.user(userId),
                json(new OutboxEntries.Snapshot(userId, sessionId, offline, null)), null);
    }

    private static String json(Object value) {
        try {
            return new ObjectMapper().writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void anExpiredReservationIsReclaimedWithANewAttempt() {
        String group = group(List.of(obligation("user:u1", null)), NOW);
        Claim lost = claim(group).claim();

        ClaimResult again = claim(group, FENCE + 1);

        assertEquals(List.of(group), again.claim().groupIds());
        assertFalse(lost.attemptId().equals(again.claim().attemptId()));
        assertFalse(test(em -> DispatchStore.markInFlight(em, lost)), "the lost attempt no longer holds the group");
        assertTrue(test(em -> DispatchStore.markInFlight(em, again.claim())));
    }

    @Test
    void cancelReturnsOnlyAnUnsentReservation() {
        String group = group(List.of(obligation("user:u1", null)), NOW);
        Claim claim = claim(group).claim();

        assertEquals(1, count(em -> DispatchStore.cancel(em, claim.attemptId(), NOW)));
        inTransaction(em -> {
            SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, group);
            assertEquals(DispatchState.PENDING, row.getState());
            assertNull(row.getAttemptId());
            assertNull(row.getRetryFence());
            return null;
        });

        Claim next = claim(group).claim();
        assertTrue(test(em -> DispatchStore.markInFlight(em, next)));
        assertEquals(0, count(em -> DispatchStore.cancel(em, next.attemptId(), NOW)), "an attempt in flight keeps its fence");
    }

    @Test
    void retireRemovesTheGroupOnlyForItsAttempt() {
        String group = group(List.of(obligation("user:u1", null), obligation("session:s1", "user:u1")), NOW);
        String other = group(List.of(obligation("user:u1", null)), NOW + 10);
        Claim claim = claim(group).claim();

        assertFalse(test(em -> DispatchStore.retire(em, group, UUID.randomUUID().toString(), NOW)));
        assertTrue(test(em -> DispatchStore.retire(em, group, claim.attemptId(), NOW)));

        inTransaction(em -> {
            assertNull(em.find(SwitchyardDispatchEntity.class, group));
            assertEquals(1L, em.createQuery("SELECT COUNT(b) FROM SwitchyardObligationEntity b", Long.class).getSingleResult());
            assertEquals(List.of("user:u1"), em.createQuery("SELECT o.ownerKey FROM SwitchyardOwnerEntity o", String.class).getResultList());
            assertTrue(em.find(SwitchyardOwnerEntity.class, new SwitchyardOwnerEntity.Key("user:u1", obligationOf(em, other))) != null);
            return null;
        });
    }

    @Test
    void aStaleFailureCannotOverwriteACommittedCallback() {
        String group = group(List.of(obligation("user:u1", null)), NOW);
        Claim claim = claim(group).claim();
        assertTrue(test(em -> DispatchStore.markInFlight(em, claim)));
        long read = inTransaction(em -> em.find(SwitchyardDispatchEntity.class, group).getVersion());

        try (EntityManager relay = factory.createEntityManager()) {
            relay.getTransaction().begin();
            SwitchyardDispatchEntity seen = relay.find(SwitchyardDispatchEntity.class, group);
            assertEquals(read, seen.getVersion());

            assertTrue(test(em -> DispatchStore.retire(em, group, claim.attemptId(), NOW)), "the callback commits first");

            seen.setState(DispatchState.PENDING);
            assertThrows(OptimisticLockException.class, relay::flush);
            relay.getTransaction().rollback();
        }
        assertFalse(test(em -> DispatchStore.fail(em, group, claim.attemptId(), read, NOW + 100, "timeout", NOW)));
        inTransaction(em -> {
            assertNull(em.find(SwitchyardDispatchEntity.class, group));
            return null;
        });
    }

    @Test
    void failRecordsTheFirstFailureOnlyForTheVersionItRead() {
        String group = group(List.of(obligation("user:u1", null)), NOW);
        Claim claim = claim(group).claim();
        long version = inTransaction(em -> em.find(SwitchyardDispatchEntity.class, group).getVersion());

        assertTrue(test(em -> DispatchStore.fail(em, group, claim.attemptId(), version, NOW + 100, "timeout", NOW)));
        assertFalse(test(em -> DispatchStore.fail(em, group, claim.attemptId(), version, NOW + 200, "timeout", NOW + 50)));

        inTransaction(em -> {
            SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, group);
            assertEquals(DispatchState.PENDING, row.getState());
            assertEquals(NOW + 100, row.getDueAt());
            assertEquals(NOW, row.getFailedSince());
            return null;
        });
    }

    @Test
    void aFailedItemDeadLettersTheWholeGroupWhichSurvivesARestart() {
        String group = group(List.of(obligation("user:u1", null), obligation("session:s1", "user:u1")), NOW);
        List<String> ids = obligations(group);
        Claim claim = claim(group).claim();

        assertEquals(1, count(settle(claim, Map.of(group, Disposition.deadLetter("not_applicable")), NOW + 10)));

        List<Entry> entries = inTransaction(em -> DispatchStore.list(em, SOURCE, EPOCH, "realm", 10));
        assertEquals(ids, entries.stream().map(Entry::obligationId).toList());
        for (Entry entry : entries) {
            assertEquals(group, entry.groupId());
            assertEquals(DispatchState.DEAD_LETTER, entry.state());
            assertEquals("not_applicable", entry.reason());
            assertNull(entry.dueAt());
        }
        assertEquals(List.of(), inTransaction(em -> DispatchStore.due(em, SOURCE, EPOCH, 0, Long.MAX_VALUE - 1, 10)));
    }

    // R-SPI-93: the capture report counts the current epoch's obligations of this source by state
    @Test
    void theSummaryCountsPendingAndDeadLetteredObligationsOfTheEpoch() {
        String dead = UUID.randomUUID().toString();
        inTransaction(em -> {
            DispatchStore.record(em, SOURCE, EPOCH, dead, List.of(obligation("user:u1", null), obligation("session:s1", "user:u1")), NOW - 20, NOW);
            DispatchStore.record(em, SOURCE, EPOCH, UUID.randomUUID().toString(), List.of(obligation("user:u2", null)), NOW - 10, NOW);
            DispatchStore.record(em, SOURCE, "epoch-0", UUID.randomUUID().toString(), List.of(obligation("user:u3", null)), NOW - 30, NOW);
            DispatchStore.record(em, ClusterName.GREEN, EPOCH, UUID.randomUUID().toString(), List.of(obligation("user:u4", null)), NOW - 40, NOW);
            return null;
        });
        assertEquals(1, count(settle(claim(dead).claim(), Map.of(dead, Disposition.deadLetter("not_applicable")), NOW + 10)));

        assertEquals(new OutboxSummary(1, 2, NOW - 20, NOW - 10, null, OutboxSummary.Crossings.NONE), inTransaction(em -> DispatchStore.summary(em, SOURCE, EPOCH)));
        assertEquals(OutboxSummary.EMPTY, inTransaction(em -> DispatchStore.summary(em, SOURCE, "epoch-2")));
    }

    // R-STA-49: the summary counts the parked groups with the oldest return, the other cluster's receipts and the listed attempts held here
    @Test
    void theSummaryCountsWhatTheClusterHoldsAgainstCrossings() {
        List<String> parked = List.of(group(List.of(obligation("user:u1", null)), NOW), group(List.of(obligation("user:u2", null)), NOW));
        group(List.of(obligation("user:u3", null)), NOW);
        inTransaction(em -> {
            for (int i = 0; i < parked.size(); i++) {
                SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, parked.get(i));
                row.setState(DispatchState.PARKED);
                row.setReturnedAt(NOW + 10 * (i + 1));
            }
            for (ClusterName from : List.of(SOURCE.peer(), SOURCE.peer(), SOURCE.peer(), SOURCE)) {
                SwitchyardReceiptEntity receipt = new SwitchyardReceiptEntity();
                receipt.setEpoch(EPOCH);
                receipt.setSourceCluster(from);
                receipt.setRealmId("realm");
                receipt.setObligationId(UUID.randomUUID().toString());
                em.persist(receipt);
            }
            return null;
        });
        NewObligation confirmed = obligation("user:u4", null);
        group(List.of(confirmed), NOW);
        assertEquals(2, count(em -> DispatchStore.storeListings(em, SOURCE, EPOCH, "realm", List.of(new ApplyAnswer.Listing(confirmed.obligationId(),
                List.of(new ApplyAnswer.ListedAttempt(UUID.randomUUID(), List.of("p1", "p2"))))))));

        assertEquals(new OutboxSummary.Crossings(2, NOW + 10, 3, 2), inTransaction(em -> DispatchStore.summary(em, SOURCE, EPOCH)).crossings());
        OutboxSummary capped = inTransaction(em -> DispatchStore.summary(em, SOURCE, EPOCH, 1L));
        assertEquals(new OutboxSummary.Crossings(2, NOW + 10, 2, 2), capped.crossings(), "each count stops at one more than the limit");
        assertTrue(capped.capped(capped.crossings().receipts()));
        assertEquals(OutboxSummary.Crossings.NONE, inTransaction(em -> DispatchStore.summary(em, SOURCE, "epoch-2")).crossings());
    }

    // R-STA-43, D-378: a refresh counts up to one more than the limit, and the oldest pending obligation skips the dead letters before it
    @Test
    void aLimitedSummaryCountsUpToOneMoreThanTheLimit() {
        String dead = UUID.randomUUID().toString();
        inTransaction(em -> {
            DispatchStore.record(em, SOURCE, EPOCH, dead, List.of(obligation("user:u1", null), obligation("session:s1", "user:u1")), NOW - 30, NOW);
            for (int i = 0; i < 4; i++) {
                DispatchStore.record(em, SOURCE, EPOCH, UUID.randomUUID().toString(), List.of(obligation("user:p" + i, null)), NOW - 10 + i, NOW);
            }
            return null;
        });
        assertEquals(1, count(settle(claim(dead).claim(), Map.of(dead, Disposition.deadLetter("not_applicable")), NOW + 10)));

        assertEquals(new OutboxSummary(4, 2, NOW - 30, NOW - 10, 10L, OutboxSummary.Crossings.NONE), inTransaction(em -> DispatchStore.summary(em, SOURCE, EPOCH, 10L)));
        OutboxSummary capped = inTransaction(em -> DispatchStore.summary(em, SOURCE, EPOCH, 3L));
        assertEquals(4, capped.outstanding());
        assertTrue(capped.outstandingCapped());
        assertFalse(capped.deadLettersCapped());
        assertEquals(NOW - 10, capped.oldestPendingCreatedAt());
        OutboxSummary none = inTransaction(em -> DispatchStore.summary(em, SOURCE, "epoch-2", 3L));
        assertTrue(none.isEmpty());
        assertFalse(none.outstandingCapped());
    }

    @Test
    void aRetryMakesTheGroupPendingAtItsDueTimeWithoutAFence() {
        String group = group(List.of(obligation("user:u1", null), obligation("user:u2", null)), NOW);
        Claim claim = claim(group).claim();

        assertEquals(1, count(settle(claim, Map.of(group, Disposition.retry(NOW + 200, "expired")), NOW + 10)));

        inTransaction(em -> {
            SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, group);
            assertEquals(DispatchState.PENDING, row.getState());
            assertEquals(NOW + 200, row.getDueAt());
            assertEquals(NOW + 10, row.getFailedSince());
            assertEquals("expired", row.getReason());
            assertNull(row.getRetryFence(), "the controller settled the batch, so nothing of it can still apply");
            assertEquals(claim.attemptId(), row.getAttemptId(), "a late confirmation of the attempt still retires it");
            return null;
        });
    }

    // R-SPI-127, R-SPI-81: a missing reference that the controller returns retries with the backoff until its ready time runs out
    @Test
    void aMissingReferenceRetriesWithTheBackoffUntilItsReadyTimeRunsOut() {
        String group = group(List.of(obligation("user:u1", null)), NOW);
        Map<String, Disposition> missing = Map.of(group, Disposition.limited("missing_reference realm_role admin"));
        DispatchStore.RetryLimit limit = new DispatchStore.RetryLimit(NOW + 1_000, 10_000, failing -> 100 + failing);

        Claim first = claim(group).claim();
        assertEquals(List.of(), inTransaction(em -> DispatchStore.settle(em, SOURCE, EPOCH, "realm", first.attemptId(), missing, NOW + 10, limit)).exhausted());
        inTransaction(em -> {
            SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, group);
            assertEquals(DispatchState.PENDING, row.getState());
            assertEquals(NOW + 10 + 100, row.getDueAt());
            assertEquals("missing_reference realm_role admin", row.getReason());
            assertNull(row.getRetryFence());
            return null;
        });

        Claim second = claim(group, NOW + 5_000).claim();
        assertEquals(List.of(), inTransaction(em -> DispatchStore.settle(em, SOURCE, EPOCH, "realm", second.attemptId(), missing, NOW + 5_000, limit)).exhausted());
        assertEquals(NOW + 5_000 + 100 + 4_990, (long) inTransaction(em -> em.find(SwitchyardDispatchEntity.class, group).getDueAt()), "the backoff grows with the time it fails");

        Claim third = claim(group, NOW + 11_000).claim();
        assertEquals(List.of(), inTransaction(em -> DispatchStore.settle(em, SOURCE, EPOCH, "realm", third.attemptId(), missing, NOW + 10_999, limit)).exhausted(),
                "the time before the destination was ready is not charged");

        Claim last = claim(group, NOW + 23_000).claim();
        DispatchStore.Settled exhausted = inTransaction(em -> DispatchStore.settle(em, SOURCE, EPOCH, "realm", last.attemptId(), missing, NOW + 23_000, limit));
        assertEquals(List.of(group), exhausted.exhausted());
        assertEquals(1, exhausted.deadLettered());
        inTransaction(em -> {
            SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, group);
            assertEquals(DispatchState.DEAD_LETTER, row.getState());
            assertEquals("missing_reference realm_role admin", row.getReason(), "the dead letter keeps what is missing");
            return null;
        });
    }

    /** D-376: a confirmation names the attempt and realm and retires all of its groups there, without counting their members. */
    @Test
    void aConfirmationRetiresEveryGroupOfTheAttemptInItsRealmAndAStaleOneNothing() {
        String first = group(List.of(obligation("user:u1", null), obligation("user:u2", null)), NOW);
        String second = group(List.of(obligation("user:u1", null)), NOW);
        Claim claim = claim(first).claim();
        assertEquals(sorted(first, second), claim.groupIds());

        assertEquals(0, count(em -> DispatchStore.settle(em, SOURCE, EPOCH, "realm", UUID.randomUUID().toString(), Map.of(), NOW, NO_LIMIT).groups()),
                "another attempt's outcome is stale");
        assertEquals(0, count(em -> DispatchStore.settle(em, SOURCE, EPOCH, "other-realm", claim.attemptId(), Map.of(), NOW, NO_LIMIT).groups()),
                "another realm's batch settles only that realm's groups");
        assertEquals(0, count(em -> DispatchStore.settle(em, SOURCE, "epoch-0", "realm", claim.attemptId(), Map.of(), NOW, NO_LIMIT).groups()));
        assertEquals(0, count(em -> DispatchStore.settle(em, SOURCE.peer(), EPOCH, "realm", claim.attemptId(), Map.of(), NOW, NO_LIMIT).groups()));
        assertEquals(3, inTransaction(em -> DispatchStore.list(em, SOURCE, EPOCH, "realm", 10)).size());

        assertEquals(new DispatchStore.Settled(2, 3, 0), inTransaction(em -> DispatchStore.settle(em, SOURCE, EPOCH, "realm", claim.attemptId(), Map.of(), NOW, NO_LIMIT)),
                "an attempt in flight, before the sender recorded the queue, confirms each obligation of its groups once");
        assertStoreEmpty();
        assertEquals(0, count(settle(claim, Map.of(), NOW)), "a repeated confirmation changes nothing");
        assertEquals(0, count(em -> DispatchStore.queued(em, claim.attemptId(), claim.groupIds(), "queue-1")),
                "the sender's later acceptance finds nothing");
    }

    @Test
    void aFailureSettlesOnlyItsGroupWhileTheOthersOfTheBatchRetireAndADeadLetterStays() {
        String failing = group(List.of(obligation("user:u1", null)), NOW);
        String applied = group(List.of(obligation("user:u1", null)), NOW);
        Claim claim = claim(failing).claim();

        assertEquals(new DispatchStore.Settled(2, 1, 1),
                inTransaction(em -> DispatchStore.settle(em, SOURCE, EPOCH, "realm", claim.attemptId(), Map.of(failing, Disposition.deadLetter("no resync")), NOW, NO_LIMIT)),
                "R-MET-27: the dead letter counts its obligations");

        inTransaction(em -> {
            assertNull(em.find(SwitchyardDispatchEntity.class, applied));
            assertEquals(DispatchState.DEAD_LETTER, em.find(SwitchyardDispatchEntity.class, failing).getState());
            return null;
        });
        assertEquals(0, count(settle(claim, Map.of(), NOW + 1)), "a dead letter waits for the administrator, even for a late confirmation");
    }

    @Test
    void requeueRestartsTheWholeGroupAfterTheFenceAndMakesOldOutcomesStale() {
        String group = group(List.of(obligation("user:u1", null), obligation("user:u2", null)), NOW);
        List<String> ids = obligations(group);
        Claim claim = claim(group).claim();
        count(settle(claim, Map.of(group, Disposition.deadLetter("refused")), NOW));

        assertEquals(2, count(em -> DispatchStore.requeue(em, SOURCE, EPOCH, "realm", List.of(ids.get(1)), NOW + 1)));

        inTransaction(em -> {
            SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, group);
            assertEquals(DispatchState.PENDING, row.getState());
            assertNull(row.getAttemptId());
            assertNull(row.getReason());
            assertNull(row.getFailedSince());
            assertEquals(FENCE, row.getDueAt(), "a requeued group waits for the old attempt's fence");
            return null;
        });
        assertEquals(ids, obligations(group), "requeue keeps the obligation IDs");
        assertEquals(0, count(settle(claim, Map.of(), NOW + 2)), "the old attempt cannot retire the requeued group");
        assertEquals(0, count(em -> DispatchStore.requeue(em, SOURCE, EPOCH, "other-realm", ids, NOW + 2)));
    }

    @Test
    void requeueLeavesAnAttemptInProgressAlone() {
        String group = group(List.of(obligation("user:u1", null)), NOW);
        Claim claim = claim(group).claim();

        assertEquals(0, count(em -> DispatchStore.requeue(em, SOURCE, EPOCH, "realm", obligations(group), NOW + 1)));
        assertEquals(claim.attemptId(), inTransaction(em -> em.find(SwitchyardDispatchEntity.class, group).getAttemptId()));
    }

    @Test
    void removalDropsTheWholeGroupWithoutConfirmingIt() {
        String group = group(List.of(obligation("user:u1", null), obligation("session:s1", "user:u1")), NOW);
        List<String> ids = obligations(group);
        Claim claim = claim(group).claim();

        assertEquals(2, count(em -> DispatchStore.remove(em, SOURCE, EPOCH, "realm", List.of(ids.get(0)), NOW)));

        assertStoreEmpty();
        long receipts = inTransaction(em -> em.createQuery("SELECT COUNT(r) FROM SwitchyardReceiptEntity r", Long.class).getSingleResult());
        assertEquals(0, receipts);
        assertEquals(0, count(settle(claim, Map.of(), NOW + 2)));
    }

    @Test
    void administeringAllTakesOnlyDeadLetters() {
        String dead = group(List.of(obligation("user:u1", null)), NOW);
        String pending = group(List.of(obligation("user:u2", null)), NOW + 1_000);
        Claim claim = claim(dead).claim();
        count(settle(claim, Map.of(dead, Disposition.deadLetter("refused")), NOW));

        assertEquals(1, count(em -> DispatchStore.requeue(em, SOURCE, EPOCH, "realm", null, NOW + 1)));
        Claim again = claim(dead, FENCE + 1).claim();
        count(settle(again, Map.of(dead, Disposition.deadLetter("refused")), FENCE + 1));
        assertEquals(1, count(em -> DispatchStore.remove(em, SOURCE, EPOCH, "realm", null, NOW)));

        inTransaction(em -> {
            assertNull(em.find(SwitchyardDispatchEntity.class, dead));
            assertEquals(DispatchState.PENDING, em.find(SwitchyardDispatchEntity.class, pending).getState());
            return null;
        });
    }

    @Test
    void theAdministratorSeesEachGroupAndActsOnItAsAWhole() {
        String dead = group(List.of(obligation("user:u1", null), obligation("session:s1", "user:u1")), NOW);
        // created later, so the listing does not depend on the order of the random group IDs
        String pending = UUID.randomUUID().toString();
        inTransaction(em -> {
            DispatchStore.record(em, SOURCE, EPOCH, pending, List.of(obligation("user:u2", null)), NOW + 1, NOW + 1_000);
            return null;
        });
        List<String> ids = obligations(dead);
        Claim claim = claim(dead).claim();
        count(settle(claim, Map.of(dead, Disposition.deadLetter("not_applicable")), NOW));

        List<OutboxEntryView> entries = inTransaction(em -> new StoreOutboxAdministration(s -> em, SOURCE, () -> EPOCH).entries(null, "realm", 10));

        assertEquals(List.of(dead, dead, pending), entries.stream().map(OutboxEntryView::group).toList());
        assertEquals(OutboxEntryView.Status.DEAD_LETTER, entries.get(0).status());
        assertEquals("not_applicable", entries.get(1).reason());
        assertNull(entries.get(1).nextAttemptAt());
        assertEquals(OutboxEntryView.Status.PENDING, entries.get(2).status());
        assertEquals(NOW + 1_000, entries.get(2).nextAttemptAt());
        assertEquals(List.of(), inTransaction(em -> new StoreOutboxAdministration(s -> em, SOURCE, () -> "epoch-0").entries(null, "realm", 10)));
        assertEquals(2, count(em -> new StoreOutboxAdministration(s -> em, SOURCE, () -> EPOCH).requeue(null, "realm", List.of(ids.get(0)),
                Instant.ofEpochMilli(NOW + 1))));
        assertEquals(3, count(em -> new StoreOutboxAdministration(s -> em, SOURCE, () -> EPOCH).remove(null, "realm", List.of(ids.get(1),
                obligations(pending).get(0)))));
        assertStoreEmpty();
    }

    @Test
    void aLiveClaimTakesUnattemptedWorkBeforeItsGraceWhichTheRelayWaitsFor() {
        long grace = 2_000;
        String fresh = group(List.of(obligation("user:u1", null)), NOW + grace);

        assertEquals(Refusal.NOT_DUE, claim(fresh, NOW + grace - 1).refusal(), "the relay waits for the grace that the group was recorded with");
        Claim live = liveClaim(fresh, NOW).claim();
        assertEquals(List.of(fresh), live.groupIds());
        assertEquals(new DispatchStore.Prior(null, NOW + grace, null), live.priors().get(fresh));
        assertEquals(1, count(em -> DispatchStore.cancel(em, live, NOW)));
        assertEquals(Long.valueOf(NOW + grace), inTransaction(em -> em.find(SwitchyardDispatchEntity.class, fresh).getDueAt()), "a cancellation keeps the grace");

        Claim relay = claim(fresh, NOW + grace).claim();
        assertTrue(test(em -> DispatchStore.markInFlight(em, relay, NOW + grace + 7_000)));
        assertEquals(1, count(em -> DispatchStore.failed(em, relay.attemptId(), relay.groupIds(), NOW + grace + 8_000, "refused", NOW + grace, false)));
        assertEquals(Refusal.NOT_DUE, liveClaim(fresh, NOW + grace + 1).refusal(), "a failed group is no longer a live dispatch's first attempt");
    }

    @Test
    void aMarkCarriesTheActualFenceAndOnlyAHeldReservationIsMarked() {
        String group = group(List.of(obligation("user:u1", null)), NOW);
        Claim claim = claim(group).claim();

        assertTrue(test(em -> DispatchStore.markInFlight(em, claim, FENCE + 1)));
        inTransaction(em -> {
            SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, group);
            assertEquals(DispatchState.IN_FLIGHT, row.getState());
            assertEquals(FENCE + 1, row.getRetryFence());
            assertEquals(FENCE + 1, row.getDueAt());
            return null;
        });
        assertFalse(test(em -> DispatchStore.markInFlight(em, claim, FENCE + 2)), "an attempt in flight is not marked twice");
        assertEquals(0, count(em -> DispatchStore.cancel(em, claim, NOW)), "an attempt in flight is not cancelled");
    }

    @Test
    void theRecheckDefersOnlyToAnotherAttemptInFlightOnASharedOwner() {
        String first = group(List.of(obligation("user:u1", null)), NOW);
        Claim firstClaim = claim(first).claim();
        String second = group(List.of(obligation("session:s1", "user:u1")), NOW);
        Claim secondClaim = claim(second).claim();

        assertNull(recheck(secondClaim, CaptureRoute.DIRECT, null), "an unsent reservation does not block");
        assertTrue(test(em -> DispatchStore.markInFlight(em, firstClaim, FENCE)));
        assertEquals(Refusal.BLOCKED, recheck(secondClaim, CaptureRoute.DIRECT, null));
        assertEquals(1, count(em -> DispatchStore.queued(em, firstClaim.attemptId(), firstClaim.groupIds(), "queue-1")));
        assertEquals(Refusal.BLOCKED, recheck(secondClaim, CaptureRoute.DIRECT, "queue-1"), "a direct send never passes a queue acceptance");
        assertEquals(Refusal.BLOCKED, recheck(secondClaim, CaptureRoute.PROXY, "queue-2"), "an obsolete queue is unresolved");
        assertNull(recheck(secondClaim, CaptureRoute.PROXY, "queue-1"), "a send through the accepting queue follows it there");

        assertEquals(1, count(em -> DispatchStore.cancel(em, secondClaim, NOW)));
        assertEquals(Refusal.BUSY, recheck(secondClaim, CaptureRoute.PROXY, "queue-1"), "a cancelled reservation is no longer held");
    }

    @Test
    void aCancellationRestoresThePriorAttemptAndFenceSoALateConfirmationStillRetires() {
        String group = group(List.of(obligation("user:u1", null)), NOW);
        Claim first = claim(group).claim();
        assertTrue(test(em -> DispatchStore.markInFlight(em, first, FENCE)));

        Claim second = claim(group, FENCE + 1).claim();
        assertEquals(new DispatchStore.Prior(first.attemptId(), FENCE, FENCE), second.priors().get(group));
        assertEquals(1, count(em -> DispatchStore.cancel(em, second, FENCE + 1)));
        inTransaction(em -> {
            SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, group);
            assertEquals(DispatchState.PENDING, row.getState());
            assertEquals(first.attemptId(), row.getAttemptId());
            assertEquals(FENCE, row.getRetryFence());
            assertEquals(FENCE + 1, row.getDueAt());
            return null;
        });
        assertEquals(1, count(em -> DispatchStore.retired(em, first.attemptId(), List.of(group), NOW).groups()), "the first attempt's late confirmation");
        assertStoreEmpty();
    }

    @Test
    void outcomesChangeOnlyTheGroupsThatTheAttemptHoldsInFlight() {
        String group = group(List.of(obligation("user:u1", null)), NOW);
        Claim claim = claim(group).claim();

        assertEquals(0, count(em -> DispatchStore.failed(em, claim.attemptId(), claim.groupIds(), NOW + 1, "early", NOW, false)), "not yet in flight");
        assertEquals(0, count(em -> DispatchStore.queued(em, claim.attemptId(), claim.groupIds(), "queue-1")), "not yet in flight");
        assertTrue(test(em -> DispatchStore.markInFlight(em, claim, FENCE)));
        assertEquals(1, count(em -> DispatchStore.failed(em, claim.attemptId(), claim.groupIds(), FENCE + 100, "timeout", NOW + 10, true)));
        assertEquals(0, count(em -> DispatchStore.queued(em, claim.attemptId(), claim.groupIds(), "queue-1")), "a late queued cannot undo a failure");

        Claim retry = claim(group, FENCE + 100).claim();
        assertTrue(test(em -> DispatchStore.markInFlight(em, retry, FENCE + 10_000)));
        assertEquals(0, count(em -> DispatchStore.failed(em, claim.attemptId(), claim.groupIds(), FENCE + 200, "stale", FENCE, false)));
        assertEquals(1, count(em -> DispatchStore.failed(em, retry.attemptId(), retry.groupIds(), FENCE + 300, "again", FENCE + 200, false)));
        assertEquals(new DispatchStore.Progress(NOW, NOW + 10, null), inTransaction(em -> DispatchStore.progress(em, List.of(group)).get(group)),
                "a retry keeps the first failure");

        Claim third = claim(group, FENCE + 300).claim();
        assertTrue(test(em -> DispatchStore.markInFlight(em, third, FENCE + 10_000)));
        assertEquals(1, count(em -> DispatchStore.queued(em, third.attemptId(), third.groupIds(), "queue-1")));
        inTransaction(em -> {
            SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, group);
            assertEquals(DispatchState.QUEUED, row.getState());
            assertEquals("queue-1", row.getIncarnation());
            assertNull(row.getDueAt());
            assertNull(row.getFailedSince());
            return null;
        });
        assertEquals(0, count(em -> DispatchStore.deadLettered(em, third.attemptId(), third.groupIds(), "late", NOW)), "a queued group waits");
    }

    // R-SPI-122: a returned batch settles what was marked, sends what was not refused at once, and parks what may stay refused
    @Test
    void aReturnedBatchSettlesTheMarkedSendsTheUnnamedAtOnceAndParksTheRefused() {
        NewObligation refused = obligation("user:u1", null);
        NewObligation unnamed = obligation("user:u2", null);
        NewObligation marked = obligation("user:u3", null);
        String group = group(List.of(refused, unnamed, marked), NOW);
        Claim claim = inFlight(group, NOW);
        inTransaction(em -> {
            em.find(SwitchyardObligationEntity.class, marked.obligationId()).setSettleOnOutcome(true);
            return null;
        });

        DispatchStore.Returned result = returned(claim, List.of(crossing(refused, "p1", CrossingChange.Reason.SERVING)), NOW + 10);

        assertEquals(new DispatchStore.Returned(1, 1, 1, 1), result);
        assertEquals(List.of(refused.obligationId()), obligations(group));
        String moved = inTransaction(em -> em.find(SwitchyardObligationEntity.class, unnamed.obligationId()).getGroupId());
        inTransaction(em -> {
            SwitchyardDispatchEntity parked = em.find(SwitchyardDispatchEntity.class, group);
            assertEquals(DispatchState.PARKED, parked.getState());
            assertEquals(NOW + 10 + REFRESH, parked.getDueAt());
            assertNull(parked.getFailedSince(), "a parked group never runs out of retry time");
            assertEquals(DispatchStore.CROSSING_CHANGE, parked.getReason());
            SwitchyardDispatchEntity split = em.find(SwitchyardDispatchEntity.class, moved);
            assertEquals(DispatchState.PENDING, split.getState());
            assertEquals(NOW + 10, split.getDueAt(), "the first return sends what was not refused at once");
            assertEquals(Long.valueOf(NOW + 10), split.getReturnedAt());
            assertEquals(Buckets.of(moved), em.find(SwitchyardObligationEntity.class, unnamed.obligationId()).getBucket());
            assertEquals(1L, em.createQuery("SELECT COUNT(r) FROM SwitchyardReleaseEntity r WHERE r.obligationId = :id", Long.class)
                    .setParameter("id", marked.obligationId()).getSingleResult());
            return null;
        });
        assertEquals(NOW + 10, inTransaction(em -> DispatchStore.progress(em, List.of(group)).get(group)).retryStart(),
                "the retry time runs from the return");
        assertEquals(DispatchStore.Returned.NONE, returned(claim, List.of(), NOW + 20), "a repeated outcome finds no group");
        assertEquals(Refusal.NOT_DUE, claim(group, NOW + 10 + REFRESH - 1).refusal(), "parked until the refresh interval passed");
        assertEquals(List.of(group), claim(group, NOW + 10 + REFRESH).claim().groupIds());
    }

    // R-SPI-122: a refused update whose refusing items have receipts here, or that was listed, goes again with the backoff
    @Test
    void aRefusalThatFollowsWhatRefusedItGoesAgainWithTheBackoff() {
        NewObligation update = obligation("user:u1", null);
        String group = group(List.of(update), NOW);
        Claim first = inFlight(group, NOW);
        inTransaction(em -> {
            SwitchyardReceiptEntity receipt = new SwitchyardReceiptEntity();
            receipt.setEpoch(EPOCH);
            receipt.setSourceCluster(SOURCE.peer());
            receipt.setRealmId("realm");
            receipt.setObligationId("p1");
            em.persist(receipt);
            return null;
        });

        assertEquals(new DispatchStore.Returned(1, 0, 1, 0), returned(first, List.of(crossing(update, "p1", CrossingChange.Reason.SERVING)), NOW));
        assertEquals(Long.valueOf(NOW + 100), inTransaction(em -> em.find(SwitchyardDispatchEntity.class, group).getDueAt()));

        Claim second = inFlight(group, NOW + 100);
        assertEquals(new DispatchStore.Returned(1, 0, 1, 0), returned(second, List.of(crossing(update, "p2", CrossingChange.Reason.LISTED)), NOW + 200));
        inTransaction(em -> {
            SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, group);
            assertEquals(DispatchState.PENDING, row.getState());
            assertEquals(NOW + 200 + 100 + 200, row.getDueAt(), "the backoff grows with the time the group has been returned");
            return null;
        });
    }

    // R-SPI-122: an apply of the other cluster wakes the parked groups of its entities
    @Test
    void anApplyWakesOnlyTheParkedGroupsOfItsEntities() {
        String parked = group(List.of(obligation("user:u1", null)), NOW);
        String other = group(List.of(obligation("user:u2", null)), NOW);
        String pending = group(List.of(obligation("session:s1", "user:u1")), NOW + 50);
        for (String group : List.of(parked, other)) {
            inTransaction(em -> {
                SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, group);
                row.setState(DispatchState.PARKED);
                row.setDueAt(NOW + REFRESH);
                return null;
            });
        }

        assertEquals(1, count(em -> DispatchStore.wakeParked(em, SOURCE, EPOCH, "realm", Set.of("user:u1"), NOW + 1)));
        assertEquals(Long.valueOf(NOW + 1), inTransaction(em -> em.find(SwitchyardDispatchEntity.class, parked).getDueAt()));
        assertEquals(Long.valueOf(NOW + REFRESH), inTransaction(em -> em.find(SwitchyardDispatchEntity.class, other).getDueAt()));
        assertEquals(Long.valueOf(NOW + 50), inTransaction(em -> em.find(SwitchyardDispatchEntity.class, pending).getDueAt()), "only parked groups");
        assertEquals(0, count(em -> DispatchStore.wakeParked(em, SOURCE, "epoch-0", "realm", Set.of("user:u1"), NOW + 2)));
    }

    // R-APL-43: the lists of a confirmation are stored with the owner key of the confirmed item, once
    @Test
    void theListsOfAConfirmationAreStoredOnceForItemsStillInTheOutbox() {
        NewObligation confirmed = obligation("user:u1", null);
        group(List.of(confirmed), NOW);
        UUID attempt = UUID.randomUUID();
        List<ApplyAnswer.Listing> listings = List.of(new ApplyAnswer.Listing(confirmed.obligationId(),
                List.of(new ApplyAnswer.ListedAttempt(attempt, List.of("p1", "p2")))), new ApplyAnswer.Listing("gone",
                List.of(new ApplyAnswer.ListedAttempt(attempt, List.of("p3")))));

        assertEquals(2, count(em -> DispatchStore.storeListings(em, SOURCE, EPOCH, "realm", listings)));
        assertEquals(0, count(em -> DispatchStore.storeListings(em, SOURCE, EPOCH, "realm", listings)), "a copy stores nothing more");
        inTransaction(em -> {
            SwitchyardListedAttemptEntity row = em.find(SwitchyardListedAttemptEntity.class,
                    new SwitchyardListedAttemptEntity.Key(EPOCH, "realm", attempt.toString(), "p1"));
            assertEquals("user:u1", row.getOwnerKey());
            assertEquals(confirmed.obligationId(), row.getConfirmedObligationId());
            return null;
        });
    }

    private Claim inFlight(String group, long now) {
        Claim claim = claim(group, now).claim();
        assertTrue(test(em -> DispatchStore.markInFlight(em, claim, now + 5_000)));
        return claim;
    }

    private DispatchStore.Returned returned(Claim claim, List<CrossingChange> changes, long now) {
        return inTransaction(em -> DispatchStore.returned(em, SOURCE, EPOCH, "realm", claim.attemptId(), changes, null, now, REFRESH,
                failing -> 100 + failing));
    }

    private static CrossingChange crossing(NewObligation refused, String refusing, CrossingChange.Reason reason) {
        return new CrossingChange(refused.obligationId(), List.of(refusing), null, reason);
    }

    private static final DispatchStore.RetryLimit NO_LIMIT = new DispatchStore.RetryLimit(0, Long.MAX_VALUE, failing -> 100 + failing);

    private static Function<EntityManager, Integer> settle(Claim claim, Map<String, Disposition> failures, long now) {
        return em -> DispatchStore.settle(em, SOURCE, EPOCH, "realm", claim.attemptId(), failures, now, NO_LIMIT).groups();
    }

    private ClaimResult claim(String candidate) {
        return claim(candidate, NOW);
    }

    private ClaimResult claim(String candidate, long now) {
        return inTransaction(em -> DispatchStore.claim(em, candidate, SOURCE, EPOCH, now, Math.max(FENCE, now + 5_000), CaptureRoute.DIRECT,
                null, 16));
    }

    private ClaimResult liveClaim(String candidate, long now) {
        return inTransaction(em -> DispatchStore.claim(em, candidate, SOURCE, EPOCH, now, now + 5_000, CaptureRoute.DIRECT, null, 16, true));
    }

    private Refusal recheck(Claim claim, CaptureRoute route, String incarnation) {
        return inTransaction(em -> DispatchStore.recheck(em, claim, SOURCE, EPOCH, route, incarnation, NOW));
    }

    private String group(List<NewObligation> obligations, long dueAt) {
        String id = UUID.randomUUID().toString();
        inTransaction(em -> {
            DispatchStore.record(em, SOURCE, EPOCH, id, obligations, NOW, dueAt);
            return null;
        });
        return id;
    }

    private String groupAt(List<NewObligation> obligations, long createdAt) {
        String id = UUID.randomUUID().toString();
        inTransaction(em -> {
            DispatchStore.record(em, SOURCE, EPOCH, id, obligations, createdAt, NOW);
            return null;
        });
        return id;
    }

    private static NewObligation singleUse(String kind, String owner) {
        return new NewObligation(UUID.randomUUID().toString(), "realm", kind, owner, null, "sealed", "header");
    }

    private static NewObligation logout(String owner, String realmId, String sealedItem) {
        return new NewObligation(UUID.randomUUID().toString(), realmId, "SESSION_LOGOUT", owner, "user:u1", sealedItem, null);
    }

    private static NewObligation obligation(String owner, String container) {
        return new NewObligation(UUID.randomUUID().toString(), "realm", "USER_UPSERT", owner, container, null, null);
    }

    private static String obligationOf(EntityManager em, String group) {
        return em.createQuery("SELECT b.obligationId FROM SwitchyardObligationEntity b WHERE b.groupId = :g", String.class)
                .setParameter("g", group)
                .getSingleResult();
    }

    private List<String> obligations(String group) {
        return inTransaction(em -> em.createQuery("SELECT b.obligationId FROM SwitchyardObligationEntity b WHERE b.groupId = :g"
                + " ORDER BY b.groupPosition", String.class).setParameter("g", group).getResultList());
    }

    private void assertStoreEmpty() {
        inTransaction(em -> {
            for (String entity : List.of("SwitchyardDispatchEntity", "SwitchyardObligationEntity", "SwitchyardOwnerEntity")) {
                assertEquals(0L, em.createQuery("SELECT COUNT(x) FROM " + entity + " x", Long.class).getSingleResult(), entity);
            }
            return null;
        });
    }

    private static List<String> sorted(String... ids) {
        return Arrays.stream(ids).sorted().toList();
    }

    private boolean test(Function<EntityManager, Boolean> work) {
        return inTransaction(work);
    }

    private int count(Function<EntityManager, Integer> work) {
        return inTransaction(work);
    }

    private <T> T inTransaction(Function<EntityManager, T> work) {
        try (EntityManager em = factory.createEntityManager()) {
            em.getTransaction().begin();
            T result = work.apply(em);
            em.getTransaction().commit();
            return result;
        }
    }
}
