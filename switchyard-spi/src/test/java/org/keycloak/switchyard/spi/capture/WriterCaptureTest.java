// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.persistence.EntityManager;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.hibernate.engine.spi.SharedSessionContractImplementor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakTransactionManager;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.store.SwitchyardJpaEntityProviderFactory;

/** Collects a writer's obligations only while recording and outside an inbound apply, and holds the drain until it completes (R-CAP-31, R-SPI-119). */
class WriterCaptureTest {

    private static final String EPOCH = "11111111-1111-1111-1111-111111111111";
    private static final CaptureRecord RECORDING = new CaptureRecord(CaptureState.RECORDING, 0L, CaptureRoute.PROXY, 2L, ClusterName.BLUE, EPOCH, null);
    private static final CaptureRecord SLEEPING = new CaptureRecord(CaptureState.SLEEPING, 0L, null, 1L, null, null, null);

    private final AtomicReference<CaptureRecord> view = new AtomicReference<>(SLEEPING);
    private final RecordingDrain drain = new RecordingDrain(() -> 1_000);
    private final ObligationCounter counter = new ObligationCounter(UUID.randomUUID());
    private final WriterCapture capture = new WriterCapture(ClusterName.BLUE, "key", (realmName, epoch, obligationId, groupId, payload) -> {
        throw new AssertionError("nothing is sealed in these cases");
    }, view::get, drain, counter, () -> 1_000, 0);
    private SessionFactory factory;

    @BeforeEach
    void open() {
        drain.bootstrapCompleted();
        factory = new Configuration().setProperty("hibernate.connection.url", "jdbc:h2:mem:writer-" + UUID.randomUUID()).buildSessionFactory();
    }

    @AfterEach
    void close() {
        factory.close();
    }

    @Test
    void aTransactionThatStartedAsleepHoldsTheConfirmationUntilItCompletes() {
        try (EntityManager em = factory.createEntityManager()) {
            em.getTransaction().begin();
            capture.sessionRow(source(em), "realm", "user", "session", false);
            view.set(RECORDING);

            assertEquals(1, capture.open());
            assertEquals(1, drain.confirmation(RECORDING).waitingTransactions());

            em.getTransaction().commit();
        }
        assertEquals(0, capture.open());
        assertEquals(0, drain.confirmation(RECORDING).waitingTransactions());
    }

    @Test
    void aRolledBackWriterLeavesNoCollectorBehind() {
        view.set(RECORDING);
        try (EntityManager em = factory.createEntityManager()) {
            em.getTransaction().begin();
            capture.sessionRow(source(em), "realm", "user", "session", false);
            capture.sessionRow(source(em), "realm", "user", "other", true);
            assertEquals(1, capture.open());

            em.getTransaction().rollback();
        }
        assertEquals(0, capture.open());
        assertEquals(0, counter.counts(EPOCH).committed(), "R-STA-45: a rollback commits nothing");
    }

    @Test
    void anInboundApplyCollectsNothing() {
        view.set(RECORDING);
        KeycloakSession applying = session(true, new AtomicBoolean());
        Applying.mark(applying);
        try (EntityManager em = factory.createEntityManager()) {
            em.getTransaction().begin();
            capture.sessionRow(source(em), "realm", "user", "session", false);
            assertEquals(0, capture.open());
            em.getTransaction().rollback();
        } finally {
            Applying.closed(applying);
        }
    }

    @Test
    void refusesToRemoveAllSessionsOfARealmOnlyWhileRecording() {
        AtomicBoolean rollbackOnly = new AtomicBoolean();
        assertDoesNotThrow(() -> capture.realmSessionsRemoved(session(false, rollbackOnly)));

        view.set(RECORDING);
        assertDoesNotThrow(() -> capture.realmSessionsRemoved(session(true, rollbackOnly)));
        assertEquals(false, rollbackOnly.get());

        assertThrows(IllegalStateException.class, () -> capture.realmSessionsRemoved(session(false, rollbackOnly)));
        assertTrue(rollbackOnly.get());
    }

    @Test
    void acceptsOnlySingleUseWritesAsSingleUse() {
        assertThrows(IllegalArgumentException.class, () -> capture.singleUse(session(false, new AtomicBoolean()), "realm", new UserDelete("user")));
    }

    /** D-376: a transaction that writes to two realms records a group for each, as the target applies each realm's batch on its own. */
    @Test
    void aTransactionWritingTwoRealmsRecordsAGroupForEach() throws Exception {
        String url = "jdbc:h2:mem:writer-groups-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (Connection keepAlive = DriverManager.getConnection(url)) {
            var database = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(keepAlive));
            database.setDatabaseChangeLogTableName("DATABASECHANGELOG_SWITCHYARD");
            database.setDatabaseChangeLogLockTableName("DATABASECHANGELOGLOCK_SWITCHYARD");
            new Liquibase(SwitchyardJpaEntityProviderFactory.CHANGELOG, new ClassLoaderResourceAccessor(), database).update("");
            Configuration configuration = new Configuration().setProperty("hibernate.connection.url", url);
            SwitchyardJpaEntityProviderFactory.ENTITIES.forEach(configuration::addAnnotatedClass);
            try (SessionFactory schema = configuration.buildSessionFactory()) {
                view.set(RECORDING);
                try (EntityManager em = schema.createEntityManager()) {
                    em.getTransaction().begin();
                    capture.sessionRow(source(em), "realm-a", "u1", "s1", false);
                    capture.sessionRow(source(em), "realm-b", "u2", "s2", false);
                    capture.sessionRow(source(em), "realm-a", "u1", "s3", false);
                    em.getTransaction().commit();
                }
                try (EntityManager em = schema.createEntityManager()) {
                    List<Object[]> groups = em.createQuery("SELECT o.realmId, o.groupId, COUNT(o) FROM SwitchyardObligationEntity o"
                            + " GROUP BY o.realmId, o.groupId ORDER BY o.realmId", Object[].class).getResultList();
                    assertEquals(List.of("realm-a", "realm-b"), groups.stream().map(g -> g[0]).toList(), "one group per realm");
                    assertEquals(List.of(2L, 1L), groups.stream().map(g -> g[2]).toList());
                    assertEquals(2L, em.createQuery("SELECT COUNT(d) FROM SwitchyardDispatchEntity d", Long.class).getSingleResult(),
                            "each group is scheduled on its own");
                }
                assertEquals(3, counter.counts(EPOCH).committed(), "R-STA-45: each obligation once, after the commit");
            }
        }
    }

    private static SharedSessionContractImplementor source(EntityManager em) {
        return em.unwrap(SharedSessionContractImplementor.class);
    }

    private static KeycloakSession session(boolean mirrored, AtomicBoolean rollbackOnly) {
        KeycloakTransactionManager transactions = (KeycloakTransactionManager) Proxy.newProxyInstance(WriterCaptureTest.class.getClassLoader(),
                new Class<?>[] {KeycloakTransactionManager.class}, (proxy, method, args) -> {
                    if (method.getName().equals("setRollbackOnly")) {
                        rollbackOnly.set(true);
                        return null;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        return (KeycloakSession) Proxy.newProxyInstance(WriterCaptureTest.class.getClassLoader(), new Class<?>[] {KeycloakSession.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getAttribute" -> mirrored && Switchyard.MIRROR_INBOUND_APPLY.equals(args[0]) ? Boolean.TRUE : null;
                    case "getTransactionManager" -> transactions;
                    case "getProvider" -> null;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }
}
