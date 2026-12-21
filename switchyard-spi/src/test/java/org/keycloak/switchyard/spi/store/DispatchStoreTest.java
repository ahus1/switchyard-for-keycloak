// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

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
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.spi.store.DispatchStore.Claim;
import org.keycloak.switchyard.spi.store.DispatchStore.ClaimResult;
import org.keycloak.switchyard.spi.store.DispatchStore.NewObligation;
import org.keycloak.switchyard.spi.store.DispatchStore.Refusal;
import org.switchyardforkeycloak.spi.store.Buckets;
import org.switchyardforkeycloak.spi.store.DispatchState;
import org.switchyardforkeycloak.spi.store.SwitchyardDispatchEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardObligationEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardOwnerEntity;

/** Records, scans and claims scheduling groups on the changelog's schema in H2; {@code DispatchClaimIT} races claims on PostgreSQL. */
class DispatchStoreTest {

    private static final ClusterName SOURCE = ClusterName.BLUE;
    private static final String EPOCH = "epoch-1";
    private static final long NOW = 1_000_000;
    private static final long FENCE = NOW + 5_000;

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
            assertEquals(group, dispatch.getOriginalGroupId());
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

        assertFalse(test(em -> DispatchStore.retire(em, group, UUID.randomUUID().toString())));
        assertTrue(test(em -> DispatchStore.retire(em, group, claim.attemptId())));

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

            assertTrue(test(em -> DispatchStore.retire(em, group, claim.attemptId())), "the callback commits first");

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

    private ClaimResult claim(String candidate) {
        return claim(candidate, NOW);
    }

    private ClaimResult claim(String candidate, long now) {
        return inTransaction(em -> DispatchStore.claim(em, candidate, SOURCE, EPOCH, now, Math.max(FENCE, now + 5_000), CaptureRoute.DIRECT,
                null, 16));
    }

    private String group(List<NewObligation> obligations, long dueAt) {
        String id = UUID.randomUUID().toString();
        inTransaction(em -> {
            DispatchStore.record(em, SOURCE, EPOCH, id, obligations, NOW, dueAt);
            return null;
        });
        return id;
    }

    private static NewObligation obligation(String owner, String container) {
        return new NewObligation(UUID.randomUUID().toString(), "realm", "USER_UPSERT", owner, container, null, null);
    }

    private static String obligationOf(EntityManager em, String group) {
        return em.createQuery("SELECT b.obligationId FROM SwitchyardObligationEntity b WHERE b.groupId = :g", String.class)
                .setParameter("g", group)
                .getSingleResult();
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
