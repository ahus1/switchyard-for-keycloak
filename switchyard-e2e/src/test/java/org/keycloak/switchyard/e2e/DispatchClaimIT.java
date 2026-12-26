// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import jakarta.persistence.EntityManager;
import jakarta.persistence.OptimisticLockException;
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
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.RoutingDecision;
import org.keycloak.switchyard.spi.store.CycleStore;
import org.keycloak.switchyard.spi.store.CycleStore.Pass;
import org.keycloak.switchyard.spi.store.DispatchStore;
import org.keycloak.switchyard.spi.store.DispatchStore.Claim;
import org.keycloak.switchyard.spi.store.DispatchStore.ClaimResult;
import org.keycloak.switchyard.spi.store.DispatchStore.NewObligation;
import org.keycloak.switchyard.spi.store.DispatchStore.Refusal;
import org.keycloak.switchyard.spi.store.StateStore;
import org.keycloak.switchyard.spi.store.StateStore.Site;
import org.keycloak.switchyard.spi.store.SwitchyardJpaEntityProviderFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.switchyardforkeycloak.spi.store.Buckets;
import org.switchyardforkeycloak.spi.store.DispatchState;
import org.switchyardforkeycloak.spi.store.SwitchyardDispatchEntity;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Claims of the staged {@link DispatchStore} on the changelog's schema in PostgreSQL (T-412), with one Hibernate session factory per simulated
 * node: competing nodes never claim the same group, a claim neither waits for a locked row nor sends part of a blocked group, and a stale update
 * cannot overwrite a committed callback, which a second transaction simulates until T-422 supplies the endpoint. The staged {@link CycleStore}
 * turns a clone's copied work into receipts and removes ended cycles with the same statements on PostgreSQL (T-415).
 */
class DispatchClaimIT {

    private static final Logger LOG = LoggerFactory.getLogger(DispatchClaimIT.class);
    private static final String DATABASE = "dispatch";
    private static final ClusterName SOURCE = ClusterName.BLUE;
    private static final String EPOCH = "epoch-1";
    private static final int CLAIM_LIMIT = 16;
    private static final long FENCE_MILLIS = 60_000;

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
            statement.execute("DELETE FROM SWITCHYARD_OWNER");
            statement.execute("DELETE FROM SWITCHYARD_OUTBOX");
            statement.execute("DELETE FROM SWITCHYARD_DISPATCH");
            statement.execute("DELETE FROM SWITCHYARD_RECEIPT");
            statement.execute("DELETE FROM SWITCHYARD_STATE");
        }
    }

    @Test
    void concurrentNodesNeverClaimTheSameGroup() throws Exception {
        int users = 50;
        int groups = 2_000;
        try (EntityManager em = nodeA.createEntityManager()) {
            em.getTransaction().begin();
            for (int i = 0; i < groups; i++) {
                int user = ThreadLocalRandom.current().nextInt(users);
                List<NewObligation> obligations = i % 3 == 0 ? List.of(obligation("user:" + user, null))
                        : List.of(obligation("user:" + user, null), obligation("session:" + i, "user:" + user));
                DispatchStore.record(em, SOURCE, EPOCH, UUID.randomUUID().toString(), obligations, System.currentTimeMillis(), 0);
            }
            em.getTransaction().commit();
        }

        Map<String, String> claimedBy = new ConcurrentHashMap<>();
        List<String> twice = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger claims = new AtomicInteger();
        AtomicInteger busy = new AtomicInteger();
        AtomicInteger blocked = new AtomicInteger();
        AtomicLong slowestClaim = new AtomicLong();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<?>> workers = new ArrayList<>();
        for (int w = 0; w < 8; w++) {
            SessionFactory node = w % 2 == 0 ? nodeA : nodeB;
            workers.add(pool.submit(() -> {
                int idle = 0;
                while (idle < 20) {
                    long now = System.currentTimeMillis();
                    List<String> candidates = inTransaction(node,
                            em -> DispatchStore.due(em, SOURCE, EPOCH, ThreadLocalRandom.current().nextInt(Buckets.COUNT), now, 4));
                    if (candidates.isEmpty()) {
                        idle++;
                        Thread.sleep(20);
                        continue;
                    }
                    idle = 0;
                    for (String candidate : candidates) {
                        long start = System.nanoTime();
                        ClaimResult result = inTransaction(node, em -> DispatchStore.claim(em, candidate, SOURCE, EPOCH, now, now + FENCE_MILLIS,
                                CaptureRoute.DIRECT, null, CLAIM_LIMIT));
                        slowestClaim.accumulateAndGet(System.nanoTime() - start, Math::max);
                        if (result.claim() == null) {
                            (result.refusal() == Refusal.BLOCKED ? blocked : busy).incrementAndGet();
                            continue;
                        }
                        Claim claim = result.claim();
                        claims.incrementAndGet();
                        for (String group : claim.groupIds()) {
                            if (claimedBy.putIfAbsent(group, claim.attemptId()) != null) {
                                twice.add(group);
                            }
                        }
                        assertTrue(test(node, em -> DispatchStore.markInFlight(em, claim)));
                        SessionFactory callback = node == nodeA ? nodeB : nodeA;
                        for (String group : claim.groupIds()) {
                            assertTrue(test(callback, em -> DispatchStore.retire(em, group, claim.attemptId(), System.currentTimeMillis())));
                        }
                    }
                }
                return null;
            }));
        }
        for (Future<?> worker : workers) {
            worker.get();
        }
        pool.shutdown();

        LOG.info("EVIDENCE claims: {} groups in {} claims, {} busy and {} blocked refusals, slowest claim {} ms", claimedBy.size(), claims.get(), busy.get(),
                blocked.get(), slowestClaim.get() / 1_000_000);
        assertEquals(List.of(), twice);
        assertEquals(groups, claimedBy.size());
        assertEquals(0, rows("SWITCHYARD_DISPATCH") + rows("SWITCHYARD_OUTBOX") + rows("SWITCHYARD_OWNER"));
    }

    @Test
    void aBusyMemberPreventsAPartialClaimWithoutStallingUnrelatedKeys() throws Exception {
        long now = System.currentTimeMillis();
        String sent = group(obligation("user:u1", null));
        String both = group(obligation("user:u1", null), obligation("user:u2", null));
        String unrelated = group(obligation("user:u3", null));
        Claim inFlight = inTransaction(nodeA, em -> DispatchStore.claim(em, sent, SOURCE, EPOCH, now, now + FENCE_MILLIS, CaptureRoute.DIRECT, null,
                1)).claim();
        assertTrue(test(nodeA, em -> DispatchStore.markInFlight(em, inFlight)));

        assertEquals(Refusal.BLOCKED, claim(nodeB, both, now).refusal(), "u2 waits with u1 instead of going alone");
        assertEquals(DispatchState.PENDING, state(both));
        assertEquals(List.of(unrelated), claim(nodeB, unrelated, now).claim().groupIds());

        String locked = group(obligation("user:u4", null));
        String other = group(obligation("user:u5", null));
        try (EntityManager holder = nodeA.createEntityManager()) {
            holder.getTransaction().begin();
            assertEquals(List.of(locked), DispatchStore.claim(holder, locked, SOURCE, EPOCH, now, now + FENCE_MILLIS, CaptureRoute.DIRECT, null, 1)
                    .claim()
                    .groupIds());

            long start = System.nanoTime();
            assertEquals(Refusal.BUSY, claim(nodeB, locked, now).refusal());
            assertEquals(List.of(other), claim(nodeB, other, now).claim().groupIds());
            long millis = (System.nanoTime() - start) / 1_000_000;
            assertTrue(millis < 1_000, "claims waited " + millis + " ms for a locked row");
            holder.getTransaction().commit();
        }
    }

    @Test
    void aStaleUpdateCannotOverwriteACommittedCallback() {
        long now = System.currentTimeMillis();
        String group = group(obligation("user:u1", null));
        Claim claim = claim(nodeA, group, now).claim();
        assertTrue(test(nodeA, em -> DispatchStore.markInFlight(em, claim)));

        try (EntityManager relay = nodeA.createEntityManager()) {
            relay.getTransaction().begin();
            SwitchyardDispatchEntity seen = relay.find(SwitchyardDispatchEntity.class, group);
            long read = seen.getVersion();

            assertTrue(test(nodeB, em -> DispatchStore.retire(em, group, claim.attemptId(), System.currentTimeMillis())), "the callback commits on the other node");

            seen.setState(DispatchState.PENDING);
            seen.setDueAt(now);
            assertThrows(OptimisticLockException.class, relay::flush);
            relay.getTransaction().rollback();
            assertFalse(test(nodeA, em -> DispatchStore.fail(em, group, claim.attemptId(), read, now, "timeout", now)));
        }
        assertNull(state(group));
    }

    @Test
    void insertAndDueScanCosts() throws Exception {
        int threads = 8;
        int perThread = 400;
        long[] latencies = new long[threads * perThread];
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<?>> writers = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            int offset = t * perThread;
            SessionFactory node = t % 2 == 0 ? nodeA : nodeB;
            writers.add(pool.submit(() -> {
                for (int i = 0; i < perThread; i++) {
                    String user = "user:" + ThreadLocalRandom.current().nextInt(5_000);
                    long start = System.nanoTime();
                    inTransaction(node, em -> {
                        DispatchStore.record(em, SOURCE, EPOCH, UUID.randomUUID().toString(),
                                List.of(obligation(user, null), obligation("session:" + UUID.randomUUID(), user)), System.currentTimeMillis(),
                                System.currentTimeMillis());
                        return null;
                    });
                    latencies[offset + i] = System.nanoTime() - start;
                }
                return null;
            }));
        }
        for (Future<?> writer : writers) {
            writer.get();
        }
        pool.shutdown();
        Arrays.sort(latencies);
        LOG.info("EVIDENCE record of a user and a session, {} writers: median {} µs, p99 {} µs", threads, latencies[latencies.length / 2] / 1_000,
                latencies[latencies.length * 99 / 100] / 1_000);

        try (Connection connection = jdbc(); Statement statement = connection.createStatement()) {
            statement.execute("ANALYZE");
            String due = explain(statement, "SELECT GROUP_ID FROM SWITCHYARD_DISPATCH WHERE SOURCE_CLUSTER = 'BLUE' AND EPOCH = '" + EPOCH
                    + "' AND BUCKET = 7 AND DUE_AT <= " + System.currentTimeMillis() + " ORDER BY DUE_AT, GROUP_ID LIMIT 16");
            String oldest = explain(statement, "SELECT MIN(CREATED_AT) FROM SWITCHYARD_OUTBOX WHERE SOURCE_CLUSTER = 'BLUE' AND EPOCH = '" + EPOCH
                    + "' AND BUCKET = 7");
            LOG.info("EVIDENCE due scan of one bucket:\n{}", due);
            LOG.info("EVIDENCE oldest obligation of one bucket:\n{}", oldest);
            assertTrue(due.contains("idx_switchyard_dispatch_due"), due);
            assertTrue(oldest.contains("idx_switchyard_outbox_oldest"), oldest);
        }
    }

    @Test
    void aCloneTurnsCopiedWorkIntoReceiptsAndCleanupRemovesTheEndedCycle() throws SQLException {
        inTransaction(nodeA, em -> StateStore.commit(em, new RoutingDecision(2, SOURCE, CaptureState.RECORDING, CaptureRoute.PROXY, EPOCH, null, null,
                null), Site.COMMIT, SOURCE, 1));
        group(obligation("user:u1", null), obligation("session:s1", "user:u1"));
        String own = UUID.randomUUID().toString();
        inTransaction(nodeA, em -> {
            DispatchStore.record(em, ClusterName.GREEN, EPOCH, own, List.of(obligation("user:u2", null)), System.currentTimeMillis(), 0);
            return null;
        });

        assertEquals(2, (int) inTransaction(nodeB, em -> CycleStore.isolateClone(em, ClusterName.GREEN)));
        assertEquals(2, rows("SWITCHYARD_RECEIPT WHERE SOURCE_CLUSTER = 'BLUE' AND EPOCH = '" + EPOCH + "'"));
        assertEquals(1, rows("SWITCHYARD_OUTBOX"));
        assertEquals(1, rows("SWITCHYARD_OWNER"));
        assertEquals(1, rows("SWITCHYARD_DISPATCH WHERE GROUP_ID = '" + own + "'"));

        inTransaction(nodeA, em -> StateStore.commit(em, new RoutingDecision(3, SOURCE, CaptureState.SLEEPING, CaptureRoute.PROXY, null, null, null,
                null, EPOCH), Site.COMMIT, SOURCE, 2));
        Pass last = CycleStore.clean(work -> inTransaction(nodeB, work), 1, 10);

        assertFalse(last.more());
        assertEquals(0, rows("SWITCHYARD_OUTBOX") + rows("SWITCHYARD_DISPATCH") + rows("SWITCHYARD_OWNER") + rows("SWITCHYARD_RECEIPT"));
        assertEquals(1, rows("SWITCHYARD_STATE WHERE GENERATION = 3"), "the routing decision stays");
    }

    private static String explain(Statement statement, String sql) throws SQLException {
        StringBuilder plan = new StringBuilder();
        try (ResultSet rows = statement.executeQuery("EXPLAIN (ANALYZE, BUFFERS) " + sql)) {
            while (rows.next()) {
                plan.append(rows.getString(1)).append('\n');
            }
        }
        return plan.toString();
    }

    private static ClaimResult claim(SessionFactory node, String candidate, long now) {
        return inTransaction(node, em -> DispatchStore.claim(em, candidate, SOURCE, EPOCH, now, now + FENCE_MILLIS, CaptureRoute.DIRECT, null,
                CLAIM_LIMIT));
    }

    private static String group(NewObligation... obligations) {
        String id = UUID.randomUUID().toString();
        inTransaction(nodeA, em -> {
            DispatchStore.record(em, SOURCE, EPOCH, id, List.of(obligations), System.currentTimeMillis(), 0);
            return null;
        });
        return id;
    }

    private static DispatchState state(String group) {
        return inTransaction(nodeA, em -> {
            SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, group);
            return row == null ? null : row.getState();
        });
    }

    private static NewObligation obligation(String owner, String container) {
        return new NewObligation(UUID.randomUUID().toString(), "realm", "USER_UPSERT", owner, container, null, null);
    }

    private static long rows(String table) throws SQLException {
        try (Connection connection = jdbc(); Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
            result.next();
            return result.getLong(1);
        }
    }

    private static boolean test(SessionFactory node, Function<EntityManager, Boolean> work) {
        return inTransaction(node, work);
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
