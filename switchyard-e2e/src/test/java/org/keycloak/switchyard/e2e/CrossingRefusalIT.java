// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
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
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SingleUseRemove;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.spi.outbox.OwnerKeys;
import org.keycloak.switchyard.spi.store.DispatchStore;
import org.keycloak.switchyard.spi.store.DispatchStore.NewObligation;
import org.keycloak.switchyard.spi.store.DispatchStore.OwnObligation;
import org.keycloak.switchyard.spi.store.KeyStripes;
import org.keycloak.switchyard.spi.store.SwitchyardJpaEntityProviderFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The store side of the apply's refusals on PostgreSQL and H2 (T-458): the one owner-key join of a batch against a large outbox, timed (D-388),
 * and the single-use key stripe that a local writer holds until its end commits, so that the apply never misses an end in progress (D-390).
 * {@code -Dswitchyard.crossing.sizes=10000,100000,1000000} times larger outboxes than the default.
 */
class CrossingRefusalIT {

    private static final Logger LOG = LoggerFactory.getLogger(CrossingRefusalIT.class);
    private static final String DATABASE = "crossing";
    private static final ClusterName TARGET = ClusterName.BLUE;
    private static final String EPOCH = "11111111-1111-1111-1111-111111111111";
    private static final List<String> ENDS = List.of(SingleUseRemove.TYPE, UserDelete.TYPE, "SESSION_LOGOUT");
    private static final List<String> ALL = List.of(SingleUseRemove.TYPE, UserDelete.TYPE, "SESSION_LOGOUT", "USER_UPSERT", "FEDERATED_USER_UPSERT",
            "SESSION_SYNC", "SINGLE_USE_PUT");
    private static final int BATCH = 100;

    private static PostgreSQLContainer postgres;
    private static Connection h2KeepAlive;
    private static final Map<String, SessionFactory> NODES = new HashMap<>();
    private static final Map<String, Connection> ADMIN = new HashMap<>();

    @BeforeAll
    static void start() throws Exception {
        E2eSettings settings = E2eSettings.load();
        String password = Secrets.generate().databasePassword();
        postgres = new PostgreSQLContainer(DockerImageName.parse(settings.postgresImage()).asCompatibleSubstituteFor("postgres"))
                .withDatabaseName(DATABASE)
                .withUsername(DATABASE)
                .withPassword(password);
        postgres.start();
        open("PostgreSQL", postgres.getJdbcUrl(), DATABASE, password);
        String h2 = "jdbc:h2:mem:" + DATABASE + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=2000";
        h2KeepAlive = DriverManager.getConnection(h2);
        open("H2", h2, "", "");
    }

    private static void open(String name, String url, String user, String password) throws Exception {
        SwitchyardJpaEntityProviderFactory provider = new SwitchyardJpaEntityProviderFactory();
        Connection admin = DriverManager.getConnection(url, user, password);
        var liquibaseDatabase = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(admin));
        liquibaseDatabase.setDatabaseChangeLogTableName("DATABASECHANGELOG_SWITCHYARD");
        liquibaseDatabase.setDatabaseChangeLogLockTableName("DATABASECHANGELOGLOCK_SWITCHYARD");
        new Liquibase(provider.getChangelogLocation(), new ClassLoaderResourceAccessor(), liquibaseDatabase).update("");
        admin.setAutoCommit(true);
        ADMIN.put(name, admin);
        Configuration configuration = new Configuration().setProperty("hibernate.connection.url", url)
                .setProperty("hibernate.connection.username", user)
                .setProperty("hibernate.connection.password", password)
                .setProperty("hibernate.connection.pool_size", "8");
        provider.getEntities().forEach(configuration::addAnnotatedClass);
        NODES.put(name, configuration.buildSessionFactory());
    }

    @AfterAll
    static void stop() throws SQLException {
        NODES.values().forEach(SessionFactory::close);
        for (Connection admin : ADMIN.values()) {
            admin.close();
        }
        if (h2KeepAlive != null) {
            h2KeepAlive.close();
        }
        if (postgres != null) {
            postgres.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"PostgreSQL", "H2"})
    void theJoinOfABatchFindsItsEntitiesObligationsAmongALargeOutbox(String database) throws Exception {
        for (String size : System.getProperty("switchyard.crossing.sizes", "10000,100000").split(",")) {
            int count = Integer.parseInt(size.trim());
            empty(database);
            // the target's own user upserts, one group each, and a dead-letter end among them
            String c = "CAST(x AS VARCHAR(12))";
            sql(database, "INSERT INTO SWITCHYARD_OUTBOX (OBLIGATION_ID, SOURCE_CLUSTER, EPOCH, REALM_ID, GROUP_ID, GROUP_POSITION, BUCKET, KIND,"
                    + " OWNER_KEY, CREATED_AT) SELECT 'o-' || " + c + ", 'BLUE', '" + EPOCH + "', 'realm', 'g-' || " + c + ", 0, MOD(x, 64),"
                    + " CASE WHEN x = 2 THEN 'USER_DELETE' ELSE 'USER_UPSERT' END, 'user:u' || " + c + ", x FROM " + range(database, count));
            sql(database, "INSERT INTO SWITCHYARD_OWNER (OWNER_KEY, OBLIGATION_ID) SELECT OWNER_KEY, OBLIGATION_ID FROM SWITCHYARD_OUTBOX");
            sql(database, "INSERT INTO SWITCHYARD_DISPATCH (GROUP_ID, SOURCE_CLUSTER, EPOCH, BUCKET, STATE, VERSION) SELECT GROUP_ID, SOURCE_CLUSTER,"
                    + " EPOCH, BUCKET, CASE WHEN KIND = 'USER_DELETE' THEN 'DEAD_LETTER' ELSE 'PENDING' END, 0 FROM SWITCHYARD_OUTBOX");
            analyze(database);

            // a batch of updates of users spread over the outbox, and of users without obligations
            Set<String> owners = new TreeSet<>();
            for (int i = 1; i <= BATCH; i++) {
                owners.add(OwnerKeys.user("u" + (i % 2 == 0 ? (long) i * count / BATCH : count + i)));
            }
            owners.add(OwnerKeys.user("u2"));
            List<OwnObligation> found = inTransaction(database, em -> DispatchStore.ownObligations(em, TARGET, EPOCH, owners, ALL));
            assertEquals(BATCH / 2 + 1, found.size(), found.toString());
            assertTrue(found.stream().anyMatch(o -> o.kind().equals(UserDelete.TYPE) && o.deadLetter() && o.ownerKey().equals("user:u2")));
            assertEquals(1, inTransaction(database, em -> DispatchStore.ownObligations(em, TARGET, EPOCH, owners, ENDS)).size());

            long[] micros = new long[21];
            for (int run = 0; run < micros.length; run++) {
                long start = System.nanoTime();
                inTransaction(database, em -> DispatchStore.ownObligations(em, TARGET, EPOCH, owners, ALL));
                micros[run] = TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - start);
            }
            Arrays.sort(micros);
            LOG.info("EVIDENCE crossing join of {} owner keys against {} obligations on {}: median {} us, max {} us", owners.size(), count, database,
                    micros[micros.length / 2], micros[micros.length - 1]);
            assertTrue(micros[micros.length / 2] < 1_000_000, "the join stays far below the apply deadline");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"PostgreSQL", "H2"})
    void aLocalEndInProgressHoldsTheKeysStripeUntilItCommitsAndTheApplyThenFindsIt(String database) throws Exception {
        empty(database);
        String key = "realm-1:" + UUID.randomUUID();
        String other = "realm-1:" + UUID.randomUUID();
        while (KeyStripes.of(other) == KeyStripes.of(key)) {
            other = "realm-1:" + UUID.randomUUID();
        }
        String owner = OwnerKeys.singleUse(key);

        // the local writer takes the stripe before it removes the key and records the end, and has not committed yet
        EntityManager writer = NODES.get(database).createEntityManager();
        writer.getTransaction().begin();
        KeyStripes.lock(writer, List.of(key), true);
        String end = UUID.randomUUID().toString();
        DispatchStore.record(writer, TARGET, EPOCH, UUID.randomUUID().toString(),
                List.of(new NewObligation(end, "realm", SingleUseRemove.TYPE, owner, null, null, null)), 1, 1);
        writer.flush();

        // the apply of a put of the key does not see the uncommitted end, but cannot take the stripe either, so Guard retries
        assertEquals(List.of(), inTransaction(database, em -> DispatchStore.ownObligations(em, TARGET, EPOCH, Set.of(owner), ENDS)));
        long start = System.nanoTime();
        assertThrows(KeyStripes.Busy.class, () -> inTransaction(database, em -> {
            KeyStripes.lock(em, List.of(key), false);
            return null;
        }));
        long busyMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        String unrelated = other;
        inTransaction(database, em -> {
            KeyStripes.lock(em, List.of(unrelated), false);
            return null;
        });

        writer.getTransaction().commit();
        writer.close();

        // the retry takes the stripe and finds the end, which refuses the put
        List<OwnObligation> found = inTransaction(database, em -> {
            KeyStripes.lock(em, List.of(key), false);
            return DispatchStore.ownObligations(em, TARGET, EPOCH, Set.of(owner), ENDS);
        });
        assertEquals(List.of(end), found.stream().map(OwnObligation::obligationId).toList());
        LOG.info("EVIDENCE {} answers a held key stripe without waiting after {} ms", database, busyMillis);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PostgreSQL", "H2"})
    void theWriterWaitsForTheStripeOfAnApplyInProgress(String database) throws Exception {
        String key = "realm-1:" + UUID.randomUUID();
        EntityManager apply = NODES.get(database).createEntityManager();
        apply.getTransaction().begin();
        KeyStripes.lock(apply, List.of(key), false);

        CompletableFuture<Void> writer = CompletableFuture.runAsync(() -> inTransaction(database, em -> {
            KeyStripes.lock(em, List.of(key), true);
            return null;
        }));
        TimeUnit.MILLISECONDS.sleep(300);
        assertFalse(writer.isDone(), "the writer waits for the apply's stripe");
        apply.getTransaction().commit();
        apply.close();
        writer.get(10, TimeUnit.SECONDS);
    }

    private static String range(String database, int count) {
        return "PostgreSQL".equals(database) ? "generate_series(1, " + count + ") AS g(x)" : "SYSTEM_RANGE(1, " + count + ")";
    }

    private static void analyze(String database) throws SQLException {
        sql(database, "ANALYZE");
    }

    private static void empty(String database) throws SQLException {
        for (String table : List.of("SWITCHYARD_OWNER", "SWITCHYARD_OUTBOX", "SWITCHYARD_DISPATCH")) {
            sql(database, "DELETE FROM " + table);
        }
    }

    private static void sql(String database, String sql) throws SQLException {
        try (Statement statement = ADMIN.get(database).createStatement()) {
            statement.execute(sql);
        }
    }

    private static <T> T inTransaction(String database, Function<EntityManager, T> work) {
        try (EntityManager em = NODES.get(database).createEntityManager()) {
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
