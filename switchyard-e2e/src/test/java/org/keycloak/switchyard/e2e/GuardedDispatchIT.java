// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.crypto.spec.SecretKeySpec;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserUpsert;
import org.keycloak.switchyard.spi.ItemCipher;
import org.keycloak.switchyard.spi.capture.GroupDispatch;
import org.keycloak.switchyard.spi.capture.ObligationCounter;
import org.keycloak.switchyard.spi.capture.WriterCapture;
import org.keycloak.switchyard.spi.outbox.OutboxEntries;
import org.keycloak.switchyard.spi.outbox.OwnerKeys;
import org.keycloak.switchyard.spi.store.DispatchStore;
import org.keycloak.switchyard.spi.store.DispatchStore.NewObligation;
import org.keycloak.switchyard.spi.store.SwitchyardJpaEntityProviderFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.switchyardforkeycloak.spi.store.Buckets;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The common dispatch path (T-418) under the races of T-408 on the changelog's schema in PostgreSQL: writers on two nodes record groups and
 * dispatch most of them live, relays retry the rest, a guard of row locks stands in for Keycloak's race guard, a controlled destination answers,
 * rejects, loses answers and applies late until the deadline it was given, and the attempts crash at each barrier. Every entity reaches its
 * current state on the destination without a regression, a resurrection or a session before its user, and every group drains.
 */
class GuardedDispatchIT {

    private static final Logger LOG = LoggerFactory.getLogger(GuardedDispatchIT.class);
    private static final String DATABASE = "dispatch";
    private static final ClusterName SOURCE = ClusterName.BLUE;
    private static final String EPOCH = UUID.randomUUID().toString();
    private static final String REALM_ID = "realm-id";
    private static final String REALM = "test";
    private static final String VERSION = "26.8.3";
    private static final long WINDOW = 300;
    private static final long SKEW = 200;
    private static final int SLOTS = 30;
    private static final int CRASH_PERCENT_PER_BARRIER = 1;
    /** The longest backoff of a failed group, which a drain without faults waits for at most once. */
    private static final long LONGEST_BACKOFF_MILLIS = 60_000;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final GroupDispatch.Settings SETTINGS = new GroupDispatch.Settings(SOURCE, VERSION, WINDOW, SKEW, 16, Duration.ofHours(1).toMillis(), 60_000,
            GroupDispatch.Budget.live(Duration.ofMillis(300)), GroupDispatch.Budget.relay(Duration.ofSeconds(2)));
    private static final CaptureRecord VIEW = new CaptureRecord(CaptureState.RECORDING, 0L, CaptureRoute.DIRECT, 1L, ClusterName.GREEN, EPOCH, null);

    private static PostgreSQLContainer database;
    private static String password;
    private static SessionFactory factoryA;
    private static SessionFactory factoryB;

    private final ItemCipher cipher = new ItemCipher(new SecretKeySpec(new byte[32], "AES"));
    private final Destination destination = new Destination();
    private final ScheduledExecutorService late = Executors.newScheduledThreadPool(2);
    /** Faults are injected while the writers run; the drain after them shows that every group converges within the longest backoff. */
    private final AtomicBoolean faults = new AtomicBoolean(true);
    private final Map<String, AtomicInteger> stats = new java.util.concurrent.ConcurrentHashMap<>();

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
        try (Connection connection = jdbc(); Statement statement = connection.createStatement()) {
            var liquibaseDatabase = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(connection));
            liquibaseDatabase.setDatabaseChangeLogTableName("DATABASECHANGELOG_SWITCHYARD");
            liquibaseDatabase.setDatabaseChangeLogLockTableName("DATABASECHANGELOGLOCK_SWITCHYARD");
            new Liquibase(provider.getChangelogLocation(), new ClassLoaderResourceAccessor(), liquibaseDatabase).update("");
            // stands in for Keycloak's user and session tables: the version is the state a snapshot reads
            statement.execute("CREATE TABLE S_ENTITY (ID VARCHAR(64) PRIMARY KEY, KIND VARCHAR(8) NOT NULL, USER_ID VARCHAR(64), SLOT INT NOT NULL,"
                    + " VERSION BIGINT NOT NULL, DELETED BOOLEAN NOT NULL)");
            statement.execute("CREATE INDEX S_ENTITY_SLOT ON S_ENTITY (SLOT, KIND)");
            statement.execute("CREATE INDEX S_ENTITY_USER ON S_ENTITY (USER_ID)");
            if (!connection.getAutoCommit()) {
                connection.commit();
            }
        }
        factoryA = sessionFactory(provider);
        factoryB = sessionFactory(provider);
    }

    @AfterAll
    static void stop() {
        if (factoryA != null) {
            factoryA.close();
            factoryB.close();
        }
        if (database != null) {
            database.stop();
        }
    }

    @Test
    void guardedAttemptsKeepEveryOrderingRuleUnderRacesLossAndCrashes() throws Exception {
        Node nodeA = new Node(factoryA);
        Node nodeB = new Node(factoryB);
        int writers = 6;
        int relays = 4;
        ExecutorService pool = Executors.newFixedThreadPool(writers + relays);
        AtomicBoolean writing = new AtomicBoolean(true);
        AtomicBoolean relaying = new AtomicBoolean(true);
        List<Future<?>> writerFutures = new ArrayList<>();
        for (int w = 0; w < writers; w++) {
            Node node = w % 2 == 0 ? nodeA : nodeB;
            writerFutures.add(pool.submit(() -> {
                while (writing.get()) {
                    node.write();
                }
                return null;
            }));
        }
        List<Future<?>> relayFutures = new ArrayList<>();
        for (int r = 0; r < relays; r++) {
            Node node = r % 2 == 0 ? nodeA : nodeB;
            relayFutures.add(pool.submit(() -> {
                while (relaying.get()) {
                    if (!node.relay()) {
                        Thread.sleep(20);
                    }
                }
                return null;
            }));
        }
        Thread.sleep(10_000);
        writing.set(false);
        for (Future<?> future : writerFutures) {
            future.get(1, TimeUnit.MINUTES);
        }
        faults.set(false);
        long deadline = System.currentTimeMillis() + LONGEST_BACKOFF_MILLIS + 30_000;
        while (rows("SWITCHYARD_DISPATCH") > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(200);
        }
        relaying.set(false);
        for (Future<?> future : relayFutures) {
            future.get(1, TimeUnit.MINUTES);
        }
        pool.shutdown();
        late.shutdown();
        assertTrue(late.awaitTermination(1, TimeUnit.MINUTES));

        Map<String, Long> current = new HashMap<>();
        Set<String> gone = new HashSet<>();
        try (Connection connection = jdbc(); Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery("SELECT ID, VERSION, DELETED FROM S_ENTITY")) {
            while (result.next()) {
                if (result.getBoolean(3)) {
                    gone.add(result.getString(1));
                } else {
                    current.put(result.getString(1), result.getLong(2));
                }
            }
        }
        LOG.info("EVIDENCE guarded dispatch: {} entities, {} removed; {}; destination {}", current.size(), gone.size(), new java.util.TreeMap<>(stats),
                destination.summary());
        assertEquals(0, rows("SWITCHYARD_DISPATCH") + rows("SWITCHYARD_OUTBOX") + rows("SWITCHYARD_OWNER"), () -> "every group drained: " + left());
        assertTrue(destination.violations.isEmpty(), "no regression, resurrection or session before its user: " + destination.violations);
        assertEquals(current, destination.state(), "the destination holds the current state of every entity");
        for (String id : gone) {
            assertTrue(!destination.state().containsKey(id), "the destination removed " + id);
        }
        for (String required : List.of("crash", "uncertain", "lateApplied", "lateRefused", "rejected", "unsent", "blocked", "withUser")) {
            assertTrue(count(required) > 0, "the run exercised " + required + ": " + stats);
        }
    }

    private int count(String name) {
        AtomicInteger counter = stats.get(name);
        return counter == null ? 0 : counter.get();
    }

    private void inc(String name) {
        stats.computeIfAbsent(name, n -> new AtomicInteger()).incrementAndGet();
    }

    /** One node: its writers, relays and attempts share its session factory. */
    private final class Node {

        private final SessionFactory factory;
        private final GroupDispatch dispatch;

        private Node(SessionFactory factory) {
            this.factory = factory;
            this.dispatch = new GroupDispatch(SETTINGS, cipher, () -> VIEW, () -> null, route -> 0L, this::call, this::guard, destination::send,
                    System::currentTimeMillis, point -> {
                        if (faults.get() && ThreadLocalRandom.current().nextInt(100) < CRASH_PERCENT_PER_BARRIER) {
                            throw new Crash();
                        }
                    }, () -> () -> {
                    }, new ObligationCounter(UUID.randomUUID()));
        }

        private <T> T call(Function<EntityManager, T> work) {
            return inTransaction(factory, work);
        }

        /** One captured transaction: the business writes, then the group in the same transaction; most are dispatched live after the commit. */
        void write() {
            ThreadLocalRandom random = ThreadLocalRandom.current();
            int slot = random.nextInt(SLOTS);
            double op = random.nextDouble();
            String group = UUID.randomUUID().toString();
            long now = System.currentTimeMillis();
            try {
                call(em -> {
                    List<NewObligation> obligations = new ArrayList<>();
                    String user = first(em, "SELECT ID FROM S_ENTITY WHERE KIND = 'user' AND SLOT = ?1 AND NOT DELETED ORDER BY ID LIMIT 1 FOR UPDATE",
                            slot);
                    if (user == null) {
                        user = "u" + slot + "-" + UUID.randomUUID().toString().substring(0, 8);
                        insert(em, user, "user", null, slot);
                        obligations.add(snapshot(OwnerKeys.user(user), null, UserUpsert.TYPE, user, null));
                    } else if (op < 0.35) {
                        bump(em, user);
                        obligations.add(snapshot(OwnerKeys.user(user), null, UserUpsert.TYPE, user, null));
                    } else if (op < 0.93) {
                        String session = op < 0.5 ? null
                                : first(em, "SELECT ID FROM S_ENTITY WHERE KIND = 'session' AND USER_ID = ?1 AND NOT DELETED ORDER BY random() LIMIT 1"
                                        + " FOR UPDATE", user);
                        if (op >= 0.75 && session != null) {
                            em.createNativeQuery("UPDATE S_ENTITY SET DELETED = TRUE, VERSION = VERSION + 1 WHERE ID = ?1").setParameter(1, session)
                                    .executeUpdate();
                            obligations.add(sealed(group, new SessionLogout(session, user, false), now));
                        } else {
                            if (session == null) {
                                session = "s" + slot + "-" + UUID.randomUUID().toString().substring(0, 8);
                                insert(em, session, "session", user, slot);
                            } else {
                                bump(em, session);
                            }
                            obligations.add(snapshot(OwnerKeys.session(session), OwnerKeys.user(user), SessionSync.TYPE, user, session));
                        }
                    } else {
                        em.createNativeQuery("UPDATE S_ENTITY SET DELETED = TRUE, VERSION = VERSION + 1 WHERE ID = ?1 OR USER_ID = ?1")
                                .setParameter(1, user)
                                .executeUpdate();
                        obligations.add(sealed(group, new UserDelete(user), now));
                    }
                    DispatchStore.record(em, SOURCE, EPOCH, group, obligations, now, now + WINDOW);
                    return null;
                });
            } catch (RuntimeException e) {
                if (!lockFailure(e)) {
                    throw e;
                }
                inc("writerRetry");
                return;
            }
            inc("write");
            if (random.nextInt(100) < 75) {
                attempt(group, GroupDispatch.Origin.LIVE);
            }
        }

        boolean relay() {
            long now = System.currentTimeMillis();
            List<String> due = call(em -> DispatchStore.due(em, SOURCE, EPOCH, ThreadLocalRandom.current().nextInt(Buckets.COUNT), now, 4));
            due.forEach(group -> attempt(group, GroupDispatch.Origin.RELAY));
            return !due.isEmpty();
        }

        private void attempt(String group, GroupDispatch.Origin origin) {
            try {
                GroupDispatch.Result result = dispatch.attempt(group, origin);
                inc(result.kind().name());
                if (result.refusal() == DispatchStore.Refusal.BLOCKED || result.reason() != null && result.reason().endsWith("BLOCKED")) {
                    inc("blocked");
                }
            } catch (Crash e) {
                inc("crash");
            }
        }

        /** Locks the users, then the sessions, each in ID order, waiting until the deadline, and reads their state under the locks. */
        private boolean guard(String realmId, Set<String> users, Set<String> sessions, long deadline, Consumer<GroupDispatch.Snapshots> work) {
            try (EntityManager em = factory.createEntityManager()) {
                em.getTransaction().begin();
                try {
                    long wait = deadline - System.currentTimeMillis();
                    if (wait <= 0) {
                        return false;
                    }
                    em.createNativeQuery("SELECT set_config('lock_timeout', ?1, true)").setParameter(1, wait + "ms").getSingleResult();
                    Map<String, Long> live = new HashMap<>();
                    lock(em, users, live);
                    lock(em, sessions, live);
                    work.accept(new GroupDispatch.Snapshots() {
                        @Override
                        public String realmName() {
                            return REALM;
                        }

                        @Override
                        public SwitchyardPayload user(String userId) {
                            Long version = live.get(userId);
                            return version == null ? new UserDelete(userId) : upsert(userId, version);
                        }

                        @Override
                        public SwitchyardPayload session(String sessionId, String userId, boolean offline) {
                            Long version = live.get(sessionId);
                            return version == null ? new SessionLogout(sessionId, userId, offline)
                                    : new SessionSync(sessionId, userId, null, null, null, null, 1, version.intValue(), null, Map.of(), List.of(), offline);
                        }
                    });
                    em.getTransaction().commit();
                    return true;
                } catch (RuntimeException e) {
                    if (!lockFailure(e)) {
                        throw e;
                    }
                    inc("guardTimeout");
                    return false;
                } finally {
                    if (em.getTransaction().isActive()) {
                        em.getTransaction().rollback();
                    }
                }
            }
        }

        private void lock(EntityManager em, Set<String> ids, Map<String, Long> live) {
            if (ids.isEmpty()) {
                return;
            }
            @SuppressWarnings("unchecked")
            List<Object[]> rows = em.createNativeQuery("SELECT ID, VERSION, DELETED FROM S_ENTITY WHERE ID IN (?1) ORDER BY ID FOR UPDATE")
                    .setParameter(1, ids)
                    .getResultList();
            for (Object[] row : rows) {
                if (!(Boolean) row[2]) {
                    live.put((String) row[0], ((Number) row[1]).longValue());
                }
            }
        }
    }

    /**
     * The destination: applies a batch atomically if it arrives by its deadline, as the target's apply-by check does, and records each
     * entity's state; a stale state, a state after a removal and a session before its user are violations.
     */
    private final class Destination {

        private final Map<String, Long> users = new HashMap<>();
        private final Map<String, Long> sessions = new HashMap<>();
        private final Map<String, String> sessionUser = new HashMap<>();
        private final Set<String> removed = new HashSet<>();
        private final List<String> violations = new ArrayList<>();

        GroupDispatch.Answer send(GroupDispatch.Origin origin, CaptureRoute route, SwitchyardBatch batch, long deadline, long timeoutMillis, String expectedQueue,
                List<String> traceparents) {
            ThreadLocalRandom random = ThreadLocalRandom.current();
            int roll = faults.get() ? random.nextInt(100) : 99;
            if (batch.items().size() > 1 && batch.items().stream().anyMatch(item -> UserUpsert.TYPE.equals(item.type()))
                    && batch.items().stream().anyMatch(item -> SessionSync.TYPE.equals(item.type()))) {
                inc("withUser");
            }
            if (roll < 6) {
                inc("rejected");
                return new GroupDispatch.Answer(503, null, null, "unavailable", true, null, null);
            }
            if (roll < 10) {
                inc("unsent");
                return GroupDispatch.Answer.unsent("no connection");
            }
            if (roll < 20) {
                inc("uncertain");
                long delay = random.nextLong(2 * Math.max(1, deadline - System.currentTimeMillis()) + 1);
                late.schedule(() -> inc(apply(batch, deadline) ? "lateApplied" : "lateRefused"), delay, TimeUnit.MILLISECONDS);
                return GroupDispatch.Answer.none("timeout");
            }
            if (!apply(batch, deadline)) {
                return new GroupDispatch.Answer(409, null, null, "past its deadline", true, null, null);
            }
            return roll < 25 ? GroupDispatch.Answer.none("answer lost") : new GroupDispatch.Answer(200, null, null, null, true, null, null);
        }

        synchronized boolean apply(SwitchyardBatch batch, long deadline) {
            if (System.currentTimeMillis() > deadline) {
                return false;
            }
            for (SwitchyardItem item : batch.items()) {
                SwitchyardPayload payload;
                try {
                    payload = cipher.open(batch, item);
                } catch (ItemCipher.AuthenticationException | ItemCipher.UnknownTypeException e) {
                    violations.add("unreadable item " + item.obligationId() + ": " + e.getMessage());
                    continue;
                }
                switch (payload) {
                    case UserUpsert upsert -> {
                        long version = Long.parseLong(upsert.username());
                        check(upsert.userId(), users.get(upsert.userId()), version);
                        users.put(upsert.userId(), version);
                    }
                    case UserDelete delete -> {
                        removed.add(delete.userId());
                        users.remove(delete.userId());
                        sessionUser.entrySet().removeIf(entry -> {
                            if (entry.getValue().equals(delete.userId())) {
                                sessions.remove(entry.getKey());
                                removed.add(entry.getKey());
                                return true;
                            }
                            return false;
                        });
                    }
                    case SessionSync sync -> {
                        if (!users.containsKey(sync.userId())) {
                            violations.add("session " + sync.sessionId() + " before its user " + sync.userId());
                        }
                        long version = sync.lastSessionRefresh();
                        check(sync.sessionId(), sessions.get(sync.sessionId()), version);
                        sessions.put(sync.sessionId(), version);
                        sessionUser.put(sync.sessionId(), sync.userId());
                    }
                    case SessionLogout logout -> {
                        removed.add(logout.sessionId());
                        sessions.remove(logout.sessionId());
                        sessionUser.remove(logout.sessionId());
                    }
                    default -> violations.add("unexpected item " + payload);
                }
            }
            return true;
        }

        private void check(String id, Long applied, long version) {
            if (removed.contains(id)) {
                violations.add(id + " resurrected at version " + version);
            } else if (applied != null && applied > version) {
                violations.add(id + " regressed from " + applied + " to " + version);
            }
        }

        synchronized Map<String, Long> state() {
            Map<String, Long> state = new HashMap<>(users);
            state.putAll(sessions);
            return state;
        }

        synchronized String summary() {
            return users.size() + " users, " + sessions.size() + " sessions, " + removed.size() + " removed";
        }
    }

    private static UserUpsert upsert(String userId, long version) {
        return new UserUpsert(userId, Long.toString(version), null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null);
    }

    private static NewObligation snapshot(String owner, String container, String type, String userId, String sessionId) {
        return new NewObligation(UUID.randomUUID().toString(), REALM_ID, type, owner, container,
                json(new OutboxEntries.Snapshot(userId, sessionId, sessionId == null ? null : false, null)), null);
    }

    private NewObligation sealed(String group, SwitchyardPayload payload, long now) {
        String obligation = UUID.randomUUID().toString();
        SwitchyardItem item = cipher.seal(SwitchyardBatch.SCHEMA_VERSION, REALM, VERSION, EPOCH, obligation, UUID.fromString(group), payload);
        OutboxEntries.Owner owner = OutboxEntries.owner(payload);
        return new NewObligation(obligation, REALM_ID, item.type(), owner.key(), owner.container(), json(item),
                json(new WriterCapture.SealedHeader(SwitchyardBatch.SCHEMA_VERSION, REALM, VERSION, cipher.keyId(), now, null)));
    }

    private static String first(EntityManager em, String sql, Object parameter) {
        List<?> rows = em.createNativeQuery(sql).setParameter(1, parameter).getResultList();
        return rows.isEmpty() ? null : (String) rows.getFirst();
    }

    private static void insert(EntityManager em, String id, String kind, String userId, int slot) {
        em.createNativeQuery("INSERT INTO S_ENTITY (ID, KIND, USER_ID, SLOT, VERSION, DELETED) VALUES (?1, ?2, ?3, ?4, 1, FALSE)")
                .setParameter(1, id)
                .setParameter(2, kind)
                .setParameter(3, userId)
                .setParameter(4, slot)
                .executeUpdate();
    }

    private static void bump(EntityManager em, String id) {
        em.createNativeQuery("UPDATE S_ENTITY SET VERSION = VERSION + 1 WHERE ID = ?1").setParameter(1, id).executeUpdate();
    }

    private static boolean lockFailure(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && ("55P03".equals(sql.getSQLState()) || "40P01".equals(sql.getSQLState()))) {
                return true;
            }
        }
        return false;
    }

    private static String json(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String left() {
        StringBuilder text = new StringBuilder();
        long now = System.currentTimeMillis();
        try (Connection connection = jdbc(); Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery("SELECT d.GROUP_ID, d.STATE, d.ATTEMPT_ID, d.RETRY_FENCE, d.DUE_AT, d.FAILED_SINCE, d.REASON,"
                        + " (SELECT string_agg(o.KIND || ':' || COALESCE(o.OWNER_KEY, '-') || '/' || COALESCE(o.CONTAINER_KEY, '-'), ',' ORDER BY o.GROUP_POSITION)"
                        + " FROM SWITCHYARD_OUTBOX o WHERE o.GROUP_ID = d.GROUP_ID) FROM SWITCHYARD_DISPATCH d ORDER BY d.DUE_AT")) {
            while (result.next()) {
                text.append("\n").append(result.getString(1)).append(' ').append(result.getString(2)).append(" attempt=").append(result.getString(3))
                        .append(" fence=").append(relative(result.getObject(4), now)).append(" due=").append(relative(result.getObject(5), now))
                        .append(" failedSince=").append(relative(result.getObject(6), now)).append(" reason=").append(result.getString(7))
                        .append(" items=").append(result.getString(8));
            }
            try (ResultSet orphans = statement.executeQuery("SELECT COUNT(*) FROM SWITCHYARD_OUTBOX o WHERE NOT EXISTS (SELECT 1 FROM SWITCHYARD_DISPATCH d"
                    + " WHERE d.GROUP_ID = o.GROUP_ID)")) {
                orphans.next();
                text.append("\nobligations without a dispatch row: ").append(orphans.getLong(1));
            }
        } catch (SQLException e) {
            text.append(e);
        }
        return text.toString();
    }

    private static String relative(Object millis, long now) {
        return millis == null ? "null" : (((Number) millis).longValue() - now) + "ms";
    }

    private static long rows(String table) throws SQLException {
        try (Connection connection = jdbc(); Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
            result.next();
            return result.getLong(1);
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
                .setProperty("hibernate.connection.pool_size", "24");
        provider.getEntities().forEach(configuration::addAnnotatedClass);
        return configuration.buildSessionFactory();
    }

    private static Connection jdbc() throws SQLException {
        return DriverManager.getConnection(database.getJdbcUrl(), DATABASE, password);
    }

    private static final class Crash extends RuntimeException {
        private Crash() {
            super("crash");
        }
    }
}
