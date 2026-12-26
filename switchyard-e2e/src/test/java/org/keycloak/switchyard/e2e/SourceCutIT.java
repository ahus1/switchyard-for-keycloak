// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CutPage;
import org.keycloak.switchyard.common.CutTaken;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.common.RoutingDecision;
import org.keycloak.switchyard.spi.store.DispatchStore;
import org.keycloak.switchyard.spi.store.DispatchStore.NewObligation;
import org.keycloak.switchyard.spi.store.SourceCut;
import org.keycloak.switchyard.spi.store.StateStore;
import org.keycloak.switchyard.spi.store.StateStore.Site;
import org.keycloak.switchyard.spi.store.SwitchyardJpaEntityProviderFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Fixed source cuts of {@link SourceCut} on PostgreSQL (T-429): commits racing the take neither go missing from the cut nor extend it, an
 * administrative removal waits for or invalidates a cut, and the take and the first-blocker query are timed against the 10 s entry budget
 * (R-PRX-156, R-PRX-159, R-PRX-162, D-359, D-377). {@code -Dswitchyard.cut.sizes=10000,100000,1000000} times larger outboxes than the default.
 */
class SourceCutIT {

    private static final Logger LOG = LoggerFactory.getLogger(SourceCutIT.class);
    private static final String DATABASE = "cut";
    private static final ClusterName SOURCE = ClusterName.BLUE;
    private static final String EPOCH = "11111111-1111-1111-1111-111111111111";
    private static final String QUEUE = "22222222-2222-2222-2222-222222222222";

    private static PostgreSQLContainer database;
    private static String password;
    private static SessionFactory node;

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
        Configuration configuration = new Configuration().setProperty("hibernate.connection.url", database.getJdbcUrl())
                .setProperty("hibernate.connection.username", DATABASE)
                .setProperty("hibernate.connection.password", password)
                .setProperty("hibernate.connection.pool_size", "8");
        provider.getEntities().forEach(configuration::addAnnotatedClass);
        node = configuration.buildSessionFactory();
        inTransaction(em -> StateStore.commit(em, new RoutingDecision(2, SOURCE, CaptureState.RECORDING, CaptureRoute.PROXY, EPOCH, null, null, null),
                Site.COMMIT, SOURCE, 1));
    }

    @AfterAll
    static void stop() {
        if (node != null) {
            node.close();
        }
        if (database != null) {
            database.stop();
        }
    }

    @BeforeEach
    void empty() throws SQLException {
        sql("TRUNCATE SWITCHYARD_CUT_MEMBER, SWITCHYARD_CUT, SWITCHYARD_OWNER, SWITCHYARD_OUTBOX, SWITCHYARD_DISPATCH");
    }

    @Test
    void commitsRacingTheTakeNeitherGoMissingNorExtendTheCut() throws Exception {
        ConcurrentLinkedQueue<String> committed = new ConcurrentLinkedQueue<>();
        AtomicBoolean writing = new AtomicBoolean(true);
        List<CompletableFuture<Void>> writers = new ArrayList<>();
        for (int w = 0; w < 4; w++) {
            writers.add(CompletableFuture.runAsync(() -> {
                while (writing.get()) {
                    String id = UUID.randomUUID().toString();
                    inTransaction(em -> {
                        DispatchStore.record(em, SOURCE, EPOCH, UUID.randomUUID().toString(), List.of(obligation(id)), 1, 1);
                        return null;
                    });
                    committed.add(id);
                }
            }));
        }
        try (Connection open = jdbc()) {
            open.setAutoCommit(false);
            String uncommitted = UUID.randomUUID().toString();
            try (Statement statement = open.createStatement()) {
                statement.executeUpdate("INSERT INTO SWITCHYARD_OUTBOX (OBLIGATION_ID, SOURCE_CLUSTER, EPOCH, REALM_ID, GROUP_ID, GROUP_POSITION,"
                        + " BUCKET, KIND, CREATED_AT) VALUES ('" + uncommitted + "', 'BLUE', '" + EPOCH + "', 'realm', '" + uncommitted
                        + "', 0, 0, 'USER_UPSERT', 1)");
            }
            Thread.sleep(300);

            Set<String> before = Set.copyOf(committed);
            CutTaken cut = inTransaction(em -> SourceCut.take(em, SOURCE, EPOCH, "race", 1));
            Set<String> after = Set.copyOf(committed);
            open.commit();
            Thread.sleep(300);
            writing.set(false);
            CompletableFuture.allOf(writers.toArray(CompletableFuture[]::new)).get(30, TimeUnit.SECONDS);

            Set<String> members = members("race");
            LOG.info("EVIDENCE cut taken during {} concurrent commits: {} members, {} committed before the take, {} after it", committed.size(),
                    members.size(), before.size(), after.size());
            assertEquals(cut.members(), (long) members.size());
            assertTrue(members.containsAll(before), "every obligation committed before the take is a member");
            assertTrue(after.containsAll(members), "no obligation committed after the take is a member");
            assertFalse(members.contains(uncommitted), "a transaction open across the take does not join it");
            assertTrue(committed.size() > after.size(), "commits continued after the take");
            assertEquals(members, Set.copyOf(blockers("race")), "later commits never extend the cut");
        }
    }

    @Test
    void anAdministrativeRemovalEitherPrecedesTheCutOrInvalidatesIt() throws Exception {
        List<String> ids = List.of("o-1", "o-2", "o-3");
        for (String id : ids) {
            inTransaction(em -> {
                DispatchStore.record(em, SOURCE, EPOCH, UUID.randomUUID().toString(), List.of(obligation(id)), 1, 1);
                return null;
            });
        }
        CompletableFuture<CutTaken> racing;
        try (EntityManager removal = node.createEntityManager()) {
            removal.getTransaction().begin();
            assertEquals(1, DispatchStore.remove(removal, SOURCE, EPOCH, "realm", List.of("o-1"), System.currentTimeMillis()));
            racing = CompletableFuture.supplyAsync(() -> inTransaction(em -> SourceCut.take(em, SOURCE, EPOCH, "after-removal", 1)));
            Thread.sleep(500);
            assertFalse(racing.isDone(), "the take waits for the removal's lock on the state");
            removal.getTransaction().commit();
        }
        assertEquals(2L, racing.get(10, TimeUnit.SECONDS).members());
        assertEquals(Set.of("o-2", "o-3"), Set.copyOf(blockers("after-removal")), "listed by group, not by obligation");

        assertEquals(1, (int) inTransaction(em -> DispatchStore.remove(em, SOURCE, EPOCH, "realm", List.of("o-2"), System.currentTimeMillis())));
        CutPage page = inTransaction(em -> SourceCut.page(em, "after-removal", QUEUE, null, 10));
        assertFalse(page.open(), "a removal after the take invalidates the cut");
    }

    @Test
    void timesTheTakeAndTheFirstBlockerQueryAgainstTheEntryBudget() throws Exception {
        for (String size : System.getProperty("switchyard.cut.sizes", "10000,100000").split(",")) {
            int count = Integer.parseInt(size.trim());
            empty();
            sql("INSERT INTO SWITCHYARD_OUTBOX (OBLIGATION_ID, SOURCE_CLUSTER, EPOCH, REALM_ID, GROUP_ID, GROUP_POSITION, BUCKET, KIND, CREATED_AT)"
                    + " SELECT md5(i::text)::uuid::text, 'BLUE', '" + EPOCH + "', 'realm', md5(i::text)::uuid::text, 0, i % 64, 'USER_UPSERT', 1"
                    + " FROM generate_series(1, " + count + ") i");
            sql("INSERT INTO SWITCHYARD_DISPATCH (GROUP_ID, SOURCE_CLUSTER, EPOCH, BUCKET, STATE, ATTEMPT_ID, INCARNATION, VERSION)"
                    + " SELECT GROUP_ID, SOURCE_CLUSTER, EPOCH, BUCKET, 'QUEUED', GROUP_ID, '" + QUEUE + "', 0 FROM SWITCHYARD_OUTBOX");
            sql("ANALYZE");

            long counting = System.nanoTime();
            CutTaken refused = inTransaction(em -> SourceCut.take(em, SOURCE, EPOCH, "refused-" + count, 1, (long) count - 1));
            long counted = millis(counting);
            assertEquals(CutTaken.Refusal.BACKLOG, refused.refusal());
            assertEquals(count, refused.members(), "R-PRX-162: the exact count before the take");

            String clear = "clear-" + count;
            long taking = System.nanoTime();
            CutTaken cut = inTransaction(em -> SourceCut.take(em, SOURCE, EPOCH, clear, 1));
            long took = millis(taking);
            long checking = System.nanoTime();
            CutPage none = inTransaction(em -> SourceCut.page(em, clear, QUEUE, null, 1));
            long checkedNone = millis(checking);
            assertEquals(count, cut.members());
            assertTrue(none.open() && none.blockers().isEmpty());
            checking = System.nanoTime();
            CutPage notServing = inTransaction(em -> SourceCut.page(em, clear, null, null, 1));
            long checkedNotServing = millis(checking);
            assertEquals(1, notServing.blockers().size(), "R-PRX-156: without an incarnation, a group the queue accepted still blocks");

            sql("UPDATE SWITCHYARD_DISPATCH SET STATE = 'PENDING', INCARNATION = NULL WHERE GROUP_ID = (SELECT MAX(OBLIGATION_ID) FROM SWITCHYARD_OUTBOX)");
            String late = "late-" + count;
            inTransaction(em -> SourceCut.take(em, SOURCE, EPOCH, late, 1));
            checking = System.nanoTime();
            CutPage one = inTransaction(em -> SourceCut.page(em, late, QUEUE, null, 1));
            long checkedLate = millis(checking);
            assertEquals(1, one.blockers().size());

            long cleaning = System.nanoTime();
            inTransaction(em -> SourceCut.invalidate(em, clear) && SourceCut.invalidate(em, late));
            int passes = 0;
            while (inTransaction(em -> SourceCut.clean(em, Long.MAX_VALUE, 10_000)).more()) {
                passes++;
            }
            LOG.info("EVIDENCE cut of {} outstanding obligations on PostgreSQL: refused count above the limit {} ms, take {} ms,"
                    + " first-blocker query without a blocker {} ms, with one late blocker {} ms, for the cluster that is not serving {} ms;"
                    + " cleanup of both cuts {} ms in {} passes of 10000 members",
                    count, counted, took, checkedNone, checkedLate, checkedNotServing, millis(cleaning), passes + 1);
        }
    }

    // R-STA-43, D-378: the refresh counts up to one more than the limit, the preflight counts exactly; the oldest entries, 1% and at most
    // the 1000 expected, are dead letters, which the probe for the oldest pending entry of each bucket skips
    @Test
    void timesTheRefreshSummaryAgainstTheExactCount() throws Exception {
        for (String size : System.getProperty("switchyard.cut.sizes", "10000,100000").split(",")) {
            for (boolean stale : List.of(false, true)) {
                summarize(Integer.parseInt(size.trim()), stale);
            }
        }
    }

    // stale: the statistics describe the empty tables, as they lag behind a fast-changing outbox
    private void summarize(int count, boolean stale) throws Exception {
        {
            int dead = Math.min(1000, count / 100);
            empty();
            sql("ALTER TABLE SWITCHYARD_OUTBOX SET (autovacuum_enabled = " + !stale + ")");
            sql("ALTER TABLE SWITCHYARD_DISPATCH SET (autovacuum_enabled = " + !stale + ")");
            sql("ANALYZE SWITCHYARD_OUTBOX");
            sql("ANALYZE SWITCHYARD_DISPATCH");
            sql("INSERT INTO SWITCHYARD_OUTBOX (OBLIGATION_ID, SOURCE_CLUSTER, EPOCH, REALM_ID, GROUP_ID, GROUP_POSITION, BUCKET, KIND, CREATED_AT)"
                    + " SELECT md5(i::text)::uuid::text, 'BLUE', '" + EPOCH + "', 'realm', md5(i::text)::uuid::text, 0, i % 64, 'USER_UPSERT', i"
                    + " FROM generate_series(1, " + count + ") i");
            sql("INSERT INTO SWITCHYARD_DISPATCH (GROUP_ID, SOURCE_CLUSTER, EPOCH, BUCKET, STATE, ATTEMPT_ID, INCARNATION, VERSION)"
                    + " SELECT GROUP_ID, SOURCE_CLUSTER, EPOCH, BUCKET, CASE WHEN CREATED_AT <= " + dead + " THEN 'DEAD_LETTER' ELSE 'PENDING' END,"
                    + " GROUP_ID, NULL, 0 FROM SWITCHYARD_OUTBOX");
            if (!stale) {
                sql("ANALYZE");
            }

            long timing = System.nanoTime();
            OutboxSummary exact = inTransaction(em -> DispatchStore.summary(em, SOURCE, EPOCH));
            long exactMillis = millis(timing);
            assertEquals(new OutboxSummary(count - dead, dead, 1L, dead + 1L, null, OutboxSummary.Crossings.NONE), exact);

            timing = System.nanoTime();
            OutboxSummary below = inTransaction(em -> DispatchStore.summary(em, SOURCE, EPOCH, 100_000L));
            long belowMillis = millis(timing);
            assertEquals(count <= 100_000, !below.outstandingCapped());
            assertEquals(dead + 1L, below.oldestPendingCreatedAt());

            long limit = count / 10;
            timing = System.nanoTime();
            OutboxSummary capped = inTransaction(em -> DispatchStore.summary(em, SOURCE, EPOCH, limit));
            long cappedMillis = millis(timing);
            assertTrue(capped.outstandingCapped());
            assertEquals(limit + 1, capped.outstanding());
            assertEquals(dead, capped.deadLetters());
            LOG.info("EVIDENCE outbox summary of {} obligations, {} dead letters, on PostgreSQL with {} statistics: exact {} ms, limited to 100000 {} ms,"
                    + " limited to {} {} ms", count, dead, stale ? "stale" : "fresh", exactMillis, belowMillis, limit, cappedMillis);
        }
    }

    private static Set<String> members(String cutId) throws SQLException {
        Set<String> ids = new HashSet<>();
        try (Connection connection = jdbc(); Statement statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT OBLIGATION_ID FROM SWITCHYARD_CUT_MEMBER WHERE CUT_ID = '" + cutId + "'")) {
            while (rows.next()) {
                ids.add(rows.getString(1));
            }
        }
        return ids;
    }

    private static List<String> blockers(String cutId) {
        List<String> ids = new ArrayList<>();
        String after = null;
        do {
            String from = after;
            CutPage page = inTransaction(em -> SourceCut.page(em, cutId, QUEUE, from, 1000));
            assertTrue(page.open());
            page.blockers().forEach(blocker -> ids.add(blocker.obligationId()));
            after = page.next();
        } while (after != null);
        return ids;
    }

    private static NewObligation obligation(String id) {
        return new NewObligation(id, "realm", "USER_UPSERT", "user:" + id, null, null, null);
    }

    private static long millis(long since) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - since);
    }

    private static void sql(String sql) throws SQLException {
        try (Connection connection = jdbc(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static <T> T inTransaction(Function<EntityManager, T> work) {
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

    private static Connection jdbc() throws SQLException {
        return DriverManager.getConnection(database.getJdbcUrl(), DATABASE, password);
    }
}
