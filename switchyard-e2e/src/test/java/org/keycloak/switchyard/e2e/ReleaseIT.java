// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import jakarta.persistence.EntityManager;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.spi.store.ReleaseStore;
import org.keycloak.switchyard.spi.store.SwitchyardJpaEntityProviderFactory;
import org.switchyardforkeycloak.spi.store.SwitchyardReceiptEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardReceiptListEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardReleaseEntity;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Releases of retired obligations on the changelog's schema in PostgreSQL (R-SPI-125, R-APL-44), with one Hibernate session factory per
 * simulated node: two nodes that claim at once get disjoint rows without waiting for each other's locks, and the target's release deletes the
 * receipts and their lists with the same statements as on H2 ({@code ReleaseTest}).
 */
class ReleaseIT {

    private static final String DATABASE = "release";
    private static final ClusterName SOURCE = ClusterName.BLUE;
    private static final String EPOCH = "epoch-1";
    private static final String REALM = "realm";

    private static PostgreSQLContainer database;
    private static String password;
    private static SessionFactory nodeA;
    private static SessionFactory nodeB;

    @BeforeAll
    static void start() throws Exception {
        E2eSettings settings = E2eSettings.load();
        password = Secrets.generate().databasePassword();
        database = new PostgreSQLContainer(DockerImageName.parse(settings.postgresImage()).asCompatibleSubstituteFor("postgres"))
                .withDatabaseName(DATABASE)
                .withUsername(DATABASE)
                .withPassword(password);
        database.start();
        SwitchyardJpaEntityProviderFactory provider = new SwitchyardJpaEntityProviderFactory();
        try (Connection connection = jdbc()) {
            var liquibaseDatabase = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(connection));
            liquibaseDatabase.setDatabaseChangeLogTableName("DATABASECHANGELOG_SWITCHYARD");
            liquibaseDatabase.setDatabaseChangeLogLockTableName("DATABASECHANGELOGLOCK_SWITCHYARD");
            new Liquibase(provider.getChangelogLocation(), new ClassLoaderResourceAccessor(), liquibaseDatabase).update("");
        }
        nodeA = sessionFactory(provider);
        nodeB = sessionFactory(provider);
    }

    @AfterAll
    static void stop() {
        if (nodeA != null) {
            nodeA.close();
            nodeB.close();
        }
        if (database != null) {
            database.stop();
        }
    }

    @AfterEach
    void empty() throws SQLException {
        try (Connection connection = jdbc(); Statement statement = connection.createStatement()) {
            statement.execute("DELETE FROM SWITCHYARD_RELEASE");
            statement.execute("DELETE FROM SWITCHYARD_RECEIPT_LIST");
            statement.execute("DELETE FROM SWITCHYARD_RECEIPT");
        }
    }

    @Test
    void nodesThatClaimAtOnceGetDisjointRowsWithoutWaiting() throws Exception {
        long now = System.currentTimeMillis();
        int rows = 1_000;
        inTransaction(nodeA, em -> {
            for (int i = 0; i < rows; i++) {
                SwitchyardReleaseEntity row = new SwitchyardReleaseEntity();
                row.setObligationId(UUID.randomUUID().toString());
                row.setSourceCluster(SOURCE);
                row.setEpoch(EPOCH);
                row.setRealmId(REALM);
                row.setRetiredAt(now);
                row.setDueAt(now);
                em.persist(row);
            }
            return null;
        });

        // node A holds its claim open while node B claims: B skips A's locked rows instead of waiting for them
        CountDownLatch claimedByA = new CountDownLatch(1);
        CountDownLatch claimedByB = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<List<String>> first = executor.submit(() -> inTransaction(nodeA, em -> {
                List<String> ids = ReleaseStore.claim(em, SOURCE, EPOCH, REALM, now, now + 60_000, 100);
                claimedByA.countDown();
                await(claimedByB);
                return ids;
            }));
            await(claimedByA);
            long started = System.nanoTime();
            List<String> second = inTransaction(nodeB, em -> ReleaseStore.claim(em, SOURCE, EPOCH, REALM, now, now + 60_000, 100));
            long waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            claimedByB.countDown();
            List<String> firstIds = first.get(30, TimeUnit.SECONDS);

            assertEquals(100, firstIds.size());
            assertEquals(100, second.size());
            Set<String> both = new HashSet<>(firstIds);
            both.retainAll(second);
            assertEquals(Set.of(), both, "no row goes into two releases");
            assertTrue(waited < 5_000, "the second claim skipped the locked rows instead of waiting, took " + waited + " ms");
        } finally {
            executor.shutdownNow();
        }

        List<String> all = new ArrayList<>();
        List<String> next;
        while (!(next = inTransaction(nodeB, em -> ReleaseStore.claim(em, SOURCE, EPOCH, REALM, now, now + 60_000, 100))).isEmpty()) {
            all.addAll(next);
        }
        assertEquals(rows - 200, all.size(), "the held-back rows stay out of later claims");
        assertEquals(rows - 200, (int) inTransaction(nodeB, em -> ReleaseStore.acknowledged(em, all)));
    }

    @Test
    void aReleaseDeletesTheReceiptsAndTheirLists() {
        String released = UUID.randomUUID().toString();
        String kept = UUID.randomUUID().toString();
        inTransaction(nodeA, em -> {
            for (String id : List.of(released, kept)) {
                SwitchyardReceiptEntity receipt = new SwitchyardReceiptEntity();
                receipt.setEpoch(EPOCH);
                receipt.setSourceCluster(SOURCE);
                receipt.setRealmId(REALM);
                receipt.setObligationId(id);
                em.persist(receipt);
                SwitchyardReceiptListEntity list = new SwitchyardReceiptListEntity();
                list.setEpoch(EPOCH);
                list.setSourceCluster(SOURCE);
                list.setRealmId(REALM);
                list.setObligationId(id);
                list.setAttemptId(UUID.randomUUID().toString());
                list.setListedObligationId(UUID.randomUUID().toString());
                em.persist(list);
            }
            return null;
        });

        ReleaseStore.Released result = inTransaction(nodeB, em -> ReleaseStore.release(em, ClusterName.GREEN, SOURCE, EPOCH, REALM, List.of(
                released, UUID.randomUUID().toString())));

        assertEquals(new ReleaseStore.Released(1, 1, 0), result);
        assertEquals(Long.valueOf(1), inTransaction(nodeA, em -> em.createQuery("SELECT COUNT(r) FROM SwitchyardReceiptEntity r", Long.class)
                .getSingleResult()));
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static <T> T inTransaction(SessionFactory node, Function<EntityManager, T> work) {
        try (EntityManager em = node.createEntityManager()) {
            em.getTransaction().begin();
            T result = work.apply(em);
            em.getTransaction().commit();
            return result;
        }
    }

    private static SessionFactory sessionFactory(SwitchyardJpaEntityProviderFactory provider) {
        Configuration configuration = new Configuration().setProperty("hibernate.connection.url", database.getJdbcUrl())
                .setProperty("hibernate.connection.username", DATABASE)
                .setProperty("hibernate.connection.password", password)
                .setProperty("hibernate.connection.pool_size", "8");
        provider.getEntities().forEach(configuration::addAnnotatedClass);
        return configuration.buildSessionFactory();
    }

    private static Connection jdbc() throws SQLException {
        return DriverManager.getConnection(database.getJdbcUrl(), DATABASE, password);
    }
}
