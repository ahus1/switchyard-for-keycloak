// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import jakarta.persistence.EntityManager;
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
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.RoutingDecision;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.spi.capture.Guard;
import org.keycloak.switchyard.spi.store.KeyStripes;
import org.keycloak.switchyard.spi.store.StateStore;
import org.keycloak.switchyard.spi.store.StateStore.Site;
import org.keycloak.switchyard.spi.store.SwitchyardJpaEntityProviderFactory;
import org.switchyardforkeycloak.spi.store.Buckets;
import org.switchyardforkeycloak.spi.store.SwitchyardStateEntity;

/** Admits a batch only in the local epoch with its marker and records each obligation's receipt once, on the changelog's schema in H2. */
class ReceiptGateTest {

    private static final String EPOCH = "11111111-1111-1111-1111-111111111111";
    private static final String OTHER_EPOCH = "22222222-2222-2222-2222-222222222222";
    private static final String REALM = "realm-id";
    private static final ReceiptGate GATE = ReceiptGate.INSTANCE;

    private Connection keepAlive;
    private SessionFactory factory;

    @BeforeEach
    void open() throws Exception {
        String url = "jdbc:h2:mem:receipts-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=2000";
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
    void refusesEveryBatchOutsideTheLocalEpochWithItsMarkerAndRecordsNothing() {
        UUID group = UUID.randomUUID();
        assertRefused(batch(EPOCH, item("o1", group)), "not recording");
        inTransaction(em -> StateStore.commit(em, new RoutingDecision(1, ClusterName.BLUE, CaptureState.SLEEPING, CaptureRoute.PROXY, null, null,
                null, null), Site.COMMIT, ClusterName.BLUE, 1));
        assertRefused(batch(EPOCH, item("o1", group)), "not recording");
        inTransaction(em -> StateStore.commit(em, new RoutingDecision(2, ClusterName.BLUE, CaptureState.RECORDING, CaptureRoute.PROXY, EPOCH, null,
                null, null), Site.COMMIT, ClusterName.BLUE, 2));
        // a premature clone: the epoch without the marker
        assertRefused(batch(EPOCH, item("o1", group)), "no clone-ready marker");
        mark();
        assertRefused(batch(OTHER_EPOCH, item("o1", group)), "records epoch " + EPOCH);
        assertEquals(0, receipts());
    }

    @Test
    void recordsEachObligationOnceAndSkipsWhatIsReceiptedUnderAnyBatchId() {
        recording();
        UUID group = UUID.randomUUID();
        assertEquals(Set.of(2), admit(batch(EPOCH, item("o2", group), item("o1", group), item("o2", group))),
                "a repeated obligation in the batch applies once");
        assertEquals(2, receipts());

        // another batch and attempt with the same obligations and a distinct change
        assertEquals(Set.of(0, 1), admit(batch(EPOCH, item("o1", group), item("o2", group), item("o3", group))));
        assertEquals(3, receipts());

        // the same obligation ID of another source or realm is a distinct change
        assertEquals(Set.of(), inTransaction(em -> GATE.admit(em, "other-realm", batch(EPOCH, item("o1", group))).skip()));
        assertEquals(Set.of(), admit(batch(ClusterName.GREEN, EPOCH, item("o1", group))));
        assertEquals(5, receipts());
    }

    @Test
    void aHeldStripeOrAConcurrentReceiptMakesTheGuardRetry() throws Exception {
        recording();
        UUID group = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        while (Buckets.of(other.toString()) == Buckets.of(group.toString())) {
            other = UUID.randomUUID();
        }
        EntityManager first = factory.createEntityManager();
        first.getTransaction().begin();
        GATE.admit(first, REALM, batch(EPOCH, item("o1", group)));

        // a wake or sleep that holds the stripe, or another apply of the same group, makes the guard retry without waiting
        assertThrows(Guard.LockFailed.class, () -> admit(batch(EPOCH, item("o9", group))));

        // another group's apply of the same obligation waits for the first, then finds its receipt taken
        CompletableFuture<Void> commit = CompletableFuture.runAsync(() -> {
            try {
                TimeUnit.MILLISECONDS.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            first.getTransaction().commit();
            first.close();
        });
        UUID concurrent = other;
        Guard.LockFailed conflict = assertThrows(Guard.LockFailed.class, () -> admit(batch(EPOCH, item("o1", concurrent))));
        commit.get(10, TimeUnit.SECONDS);
        assertInstanceOf(jakarta.persistence.PersistenceException.class, conflict.getCause());
        assertEquals(1, receipts());

        // the retry skips the effects of the receipted obligation
        assertEquals(Set.of(0), admit(batch(EPOCH, item("o1", concurrent))));
    }

    // R-APL-45, L-43: the deadline is checked again after the stripe of a single-use key, so a copy that stalled there writes no receipt
    @Test
    void aBatchThatPassesItsDeadlineWhileItLocksASingleUseKeyIsRefusedWithoutAReceipt() {
        recording();
        SwitchyardBatch batch = batch(EPOCH, item("o1", UUID.randomUUID()));
        List<SwitchyardPayload> items = List.of(new SingleUsePut("k1", null, Map.of()));
        long applyBy = 1_000;
        AtomicLong clock = new AtomicLong(applyBy);
        Runnable stall = () -> {
            try (EntityManager other = factory.createEntityManager()) {
                other.getTransaction().begin();
                assertThrows(KeyStripes.Busy.class, () -> KeyStripes.lock(other, List.of("k1"), false), "the stall comes after the stripe lock");
                other.getTransaction().rollback();
            }
            clock.set(applyBy + 1);
        };

        assertThrows(ApplyResource.TooLate.class, () -> inTransaction(em -> ApplyResource.admitAfterLocks(em, items, applyBy, clock::get, stall,
                () -> GATE.admit(em, REALM, batch))));
        assertEquals(0, receipts(), "no receipt, so a copy sent again applies");

        clock.set(applyBy);
        assertEquals(Set.of(), inTransaction(em -> ApplyResource.admitAfterLocks(em, items, applyBy, clock::get, () -> {
        }, () -> GATE.admit(em, REALM, batch)).skip()), "at the deadline the batch still applies");
        assertEquals(1, receipts());
    }

    @Test
    void theContractRequiresTheProtectedFieldsAnotherSourceAndTheApplyDeadline() {
        SwitchyardBatch valid = batch(EPOCH, item("o1", UUID.randomUUID()));
        assertEquals(List.of(), GATE.violations(valid, ClusterName.GREEN, 1L));
        assertEquals(List.of("the batch comes from this cluster, BLUE"), GATE.violations(valid, ClusterName.BLUE, 1L));
        assertEquals(List.of("missing header Switchyard-Apply-By"), GATE.violations(valid, ClusterName.GREEN, null));
        List<String> unprotected = GATE.violations(batch(null, new SwitchyardItem("USER_UPSERT", null, null, null, null, null)), ClusterName.GREEN, 1L);
        assertTrue(unprotected.contains("missing recordingEpoch") && unprotected.contains("item 0 has no obligationId or groupId"), unprotected.toString());
    }

    private void assertRefused(SwitchyardBatch batch, String reason) {
        ReceiptGate.NotActive refused = assertThrows(ReceiptGate.NotActive.class, () -> admit(batch));
        assertTrue(refused.getMessage().contains(reason), refused.getMessage());
    }

    private void recording() {
        inTransaction(em -> StateStore.commit(em, new RoutingDecision(1, ClusterName.BLUE, CaptureState.RECORDING, CaptureRoute.PROXY, EPOCH, null,
                null, null), Site.COMMIT, ClusterName.BLUE, 1));
        mark();
    }

    // stands in for the marker barrier of T-428
    private void mark() {
        inTransaction(em -> {
            SwitchyardStateEntity entity = em.find(SwitchyardStateEntity.class, SwitchyardStateEntity.SINGLETON);
            entity.setCloneMarker(UUID.randomUUID().toString());
            entity.setCloneMarkedAt(1L);
            entity.setCloneVerified(true);
            return null;
        });
    }

    private Set<Integer> admit(SwitchyardBatch batch) {
        return inTransaction(em -> GATE.admit(em, REALM, batch).skip());
    }

    private long receipts() {
        return inTransaction(em -> em.createQuery("SELECT count(r) FROM SwitchyardReceiptEntity r", Long.class).getSingleResult());
    }

    private static SwitchyardItem item(String obligation, UUID group) {
        return new SwitchyardItem("USER_UPSERT", null, null, null, obligation, group);
    }

    private static SwitchyardBatch batch(String epoch, SwitchyardItem... items) {
        return batch(ClusterName.BLUE, epoch, items);
    }

    private static SwitchyardBatch batch(ClusterName source, String epoch, SwitchyardItem... items) {
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), source, "26.8.3", "key", "realm", 1L, List.of(), List.of(),
                null, new ArrayList<>(List.of(items)), null, epoch, UUID.randomUUID());
    }

    private <T> T inTransaction(Function<EntityManager, T> work) {
        try (EntityManager em = factory.createEntityManager()) {
            em.getTransaction().begin();
            try {
                T result = work.apply(em);
                em.getTransaction().commit();
                return result;
            } catch (RuntimeException e) {
                if (em.getTransaction().isActive()) {
                    em.getTransaction().rollback();
                }
                throw e;
            }
        }
    }
}
