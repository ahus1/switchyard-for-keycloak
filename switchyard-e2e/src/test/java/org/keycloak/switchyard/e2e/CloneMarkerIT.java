// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.function.Function;

import jakarta.persistence.EntityManager;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.CloneBarrierAnswer;
import org.keycloak.switchyard.common.CloneBarrierAnswer.Phase;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.RoutingDecision;
import org.keycloak.switchyard.spi.store.CloneBarrier;
import org.keycloak.switchyard.spi.store.StateStore;
import org.keycloak.switchyard.spi.store.StateStore.Site;
import org.keycloak.switchyard.spi.store.SwitchyardJpaEntityProviderFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The staged clone-ready barrier of {@link CloneBarrier} on PostgreSQL (T-428): a transaction that wrote before the sample and commits only
 * later, as one whose client gave up, holds the marker back, while a transaction that took its ID after the sample does not; a second node
 * resumes the stored sample, and the marker is stored as verified once the delayed commit is visible (R-CAP-26, R-TST-30).
 */
class CloneMarkerIT {

    private static final Logger LOG = LoggerFactory.getLogger(CloneMarkerIT.class);
    private static final String DATABASE = "barrier";
    private static final ClusterName SOURCE = ClusterName.BLUE;
    private static final String EPOCH = "11111111-1111-1111-1111-111111111111";
    private static final String MARKER = "33333333-3333-3333-3333-333333333333";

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
        try (Connection connection = jdbc(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE PROBE (ID INT)");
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

    @Test
    void theMarkerWaitsForADelayedCommitButNotForLaterTransactions() throws Exception {
        inTransaction(nodeA, em -> StateStore.commit(em, new RoutingDecision(2, SOURCE, CaptureState.RECORDING, CaptureRoute.PROXY, EPOCH, null, null,
                null), Site.COMMIT, SOURCE, 1));
        try (Connection delayed = jdbc(); Connection later = jdbc()) {
            delayed.setAutoCommit(false);
            later.setAutoCommit(false);
            write(delayed, 1);
            Thread.sleep(50);

            long sampledAt = System.currentTimeMillis();
            CloneBarrierAnswer sampled = inTransaction(nodeA, em -> CloneBarrier.sample(em, CloneBarrier.database(em), EPOCH, SOURCE, sampledAt));
            assertEquals(Phase.WAITING, sampled.phase());
            write(later, 2);

            CloneBarrierAnswer waiting = inTransaction(nodeB, em -> CloneBarrier.check(em, CloneBarrier.database(em), EPOCH, SOURCE));
            LOG.info("EVIDENCE barrier while a transaction from before the sample is open: {}", waiting);
            assertEquals(Phase.WAITING, waiting.phase());
            assertNotNull(waiting.oldestMillis(), "the age of the delayed transaction");
            assertTrue(waiting.oldestMillis() >= 50, "the delayed transaction started before the sample: " + waiting.oldestMillis());
            CloneBarrierAnswer refusedMark = inTransaction(nodeB, em -> CloneBarrier.mark(em, CloneBarrier.database(em), EPOCH, MARKER, SOURCE,
                    System.currentTimeMillis()));
            assertEquals(Phase.WAITING, refusedMark.phase());
            assertNull(refusedMark.state().cloneMarker(), "no marker while the barrier waits");

            CloneBarrierAnswer resumed = inTransaction(nodeB, em -> CloneBarrier.sample(em, CloneBarrier.database(em), EPOCH, SOURCE,
                    System.currentTimeMillis()));
            assertEquals(sampledAt, resumed.sampledAt(), "another node resumes the stored sample");

            delayed.commit();

            CloneBarrierAnswer open = inTransaction(nodeB, em -> CloneBarrier.check(em, CloneBarrier.database(em), EPOCH, SOURCE));
            assertEquals(Phase.OPEN, open.phase(), "a transaction that took its ID after the sample does not hold the barrier");
            CloneBarrierAnswer marked = inTransaction(nodeA, em -> CloneBarrier.mark(em, CloneBarrier.database(em), EPOCH, MARKER, SOURCE,
                    System.currentTimeMillis()));
            LOG.info("EVIDENCE marker after the delayed commit: {}", marked);
            assertEquals(Phase.OPEN, marked.phase());
            assertEquals(MARKER, marked.state().cloneMarker());
            assertEquals(Boolean.TRUE, marked.state().cloneVerified());
            later.rollback();
        }
    }

    private static void write(Connection connection, int id) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("INSERT INTO PROBE (ID) VALUES (" + id + ")");
        }
    }

    private static <T> T inTransaction(SessionFactory node, Function<EntityManager, T> work) {
        try (EntityManager em = node.createEntityManager()) {
            em.getTransaction().begin();
            try {
                T result = work.apply(em);
                em.getTransaction().commit();
                return result;
            } finally {
                if (em.getTransaction().isActive()) {
                    em.getTransaction().rollback();
                }
            }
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
