// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Array;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The ordering prototype of 031 (T-408, D-366): explicit predecessor chains against bounded claims re-read under the guard, on PostgreSQL
 * with synthetic tables and attempt states, not production code. {@code p_entity} stands for Keycloak's user and session rows and their
 * row locks; the other tables for the outbox, its owner references, the dispatch rows and, for chains only, the tails and links. Each
 * obligation is its own scheduling group. Each case logs {@code EVIDENCE} lines for the plan.
 * <p>
 * Only the Maven profile {@code extended} runs it; it needs no Keycloak.
 */
class OrderingPrototypeIT {

    private static final Logger LOG = LoggerFactory.getLogger(OrderingPrototypeIT.class);
    private static final String DATABASE = "prototype";
    private static final String DEADLOCK = "40P01";
    private static final String LOCK_NOT_AVAILABLE = "55P03";
    /** The most obligations one claim reserves. */
    private static final int CLAIM_LIMIT = 16;
    private static final long FENCE_MILLIS = 1_500;

    private static PostgreSQLContainer database;
    private static String password;

    enum Scheme {
        CHAINS, CLAIMS
    }

    @BeforeAll
    static void start() throws SQLException {
        E2eSettings settings = E2eSettings.load();
        password = Secrets.generate().databasePassword();
        database = new PostgreSQLContainer(DockerImageName.parse(settings.postgresImage()).asCompatibleSubstituteFor("postgres"))
                .withDatabaseName(DATABASE)
                .withUsername(DATABASE)
                .withPassword(password);
        database.start();
        try (Connection connection = jdbc(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE p_entity (owner text PRIMARY KEY, kind text NOT NULL, parent text, version bigint NOT NULL)");
            statement.execute("CREATE INDEX p_entity_parent ON p_entity (parent)");
            statement.execute("CREATE TABLE p_outbox (id uuid PRIMARY KEY, grp uuid NOT NULL, kind text NOT NULL, sealed text, created timestamptz NOT NULL DEFAULT now())");
            statement.execute("CREATE TABLE p_owner (owner text NOT NULL, obligation uuid NOT NULL, PRIMARY KEY (owner, obligation))");
            statement.execute("CREATE INDEX p_owner_obligation ON p_owner (obligation)");
            statement.execute("CREATE TABLE p_dispatch (grp uuid PRIMARY KEY, state text NOT NULL, attempt uuid, fence timestamptz, version bigint NOT NULL DEFAULT 0)");
            statement.execute("CREATE INDEX p_dispatch_attempt ON p_dispatch (attempt)");
            statement.execute("CREATE TABLE p_tail (owner text PRIMARY KEY, last uuid, version bigint NOT NULL)");
            statement.execute("CREATE TABLE p_link (obligation uuid NOT NULL, owner text NOT NULL, predecessor uuid, PRIMARY KEY (obligation, owner))");
        }
    }

    @AfterAll
    static void stop() {
        if (database != null) {
            database.stop();
        }
    }

    @BeforeEach
    void reset() throws SQLException {
        try (Connection connection = jdbc(); Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE p_entity, p_outbox, p_owner, p_dispatch, p_tail, p_link");
        }
    }

    @Test
    void writeCostOfEachScheme() throws Exception {
        for (boolean hot : new boolean[] {false, true}) {
            for (Scheme scheme : Scheme.values()) {
                reset();
                seed(50, 4);
                Load load = writeLoad(scheme, hot, 8, 400);
                LOG.info("EVIDENCE write-cost {} {}: {} transactions, {} Switchyard rows each, median {} us, p99 {} us, tail retries {}, deadlocks {}",
                        scheme, hot ? "one hot user" : "50 users", load.transactions, String.format("%.2f", load.rows / (double) load.transactions),
                        load.percentile(50), load.percentile(99), load.retries, load.deadlocks);
                assertEquals(0, load.deadlocks, "canonical order after the flush never deadlocks");
            }
        }
    }

    @Test
    void chainsStayLinearUnderRacingAndFirstInsertions() throws Exception {
        seed(20, 0);
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            futures.add(pool.submit(() -> {
                go.await();
                try (Connection connection = jdbc()) {
                    connection.setAutoCommit(false);
                    for (int i = 0; i < 200; i++) {
                        ThreadLocalRandom random = ThreadLocalRandom.current();
                        TreeSet<String> owners = new TreeSet<>();
                        owners.add(user(random.nextInt(20)));
                        owners.add(user(random.nextInt(20)));
                        owners.add("fresh-" + (i / 10));
                        writeWithRetry(connection, Scheme.CHAINS, owners, Set.of(), "snapshot", new Load());
                    }
                }
                return null;
            }));
        }
        go.countDown();
        for (Future<?> future : futures) {
            future.get(5, TimeUnit.MINUTES);
        }
        pool.shutdown();
        int owners = 0;
        try (Connection connection = jdbc()) {
            Map<String, Set<UUID>> touched = new HashMap<>();
            try (Statement statement = connection.createStatement(); ResultSet result = statement.executeQuery("SELECT owner, obligation FROM p_owner")) {
                while (result.next()) {
                    touched.computeIfAbsent(result.getString(1), owner -> new HashSet<>()).add(result.getObject(2, UUID.class));
                }
            }
            for (Map.Entry<String, Set<UUID>> entry : touched.entrySet()) {
                List<UUID> chain = chain(connection, entry.getKey());
                assertEquals(entry.getValue(), new HashSet<>(chain), "the chain of " + entry.getKey() + " holds every obligation once");
                assertEquals(entry.getValue().size(), chain.size(), "the chain of " + entry.getKey() + " has no fork or cycle");
                owners++;
            }
        }
        LOG.info("EVIDENCE chains: {} owners, among them 20 owners first appended by 8 racing writers, each one linear chain", owners);
    }

    @Test
    void aTailAppendedBeforeALaterFlushDeadlocks() throws Exception {
        seed(2, 0);
        for (boolean tailsFirst : new boolean[] {true, false}) {
            reset();
            seed(2, 0);
            String a = user(0);
            String b = user(1);
            CountDownLatch businessLocked = new CountDownLatch(1);
            CountDownLatch tailsLocked = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            // T1 touches a and b; with tailsFirst, its flush of a happens after its tail appends, as a later Hibernate flush would
            Future<String> first = pool.submit(() -> {
                try (Connection connection = jdbc()) {
                    connection.setAutoCommit(false);
                    businessLocked.await();
                    UUID id = UUID.randomUUID();
                    if (tailsFirst) {
                        append(connection, a, id, new Load());
                        append(connection, b, id, new Load());
                        tailsLocked.countDown();
                        business(connection, a);
                    } else {
                        tailsLocked.countDown();
                        business(connection, a);
                        append(connection, a, id, new Load());
                        append(connection, b, id, new Load());
                    }
                    connection.commit();
                    return "committed";
                } catch (SQLException e) {
                    return e.getSQLState();
                }
            });
            Future<String> second = pool.submit(() -> {
                try (Connection connection = jdbc()) {
                    connection.setAutoCommit(false);
                    business(connection, a);
                    businessLocked.countDown();
                    tailsLocked.await();
                    Thread.sleep(200);
                    append(connection, a, UUID.randomUUID(), new Load());
                    connection.commit();
                    return "committed";
                } catch (SQLException e) {
                    return e.getSQLState();
                }
            });
            String one = first.get(1, TimeUnit.MINUTES);
            String two = second.get(1, TimeUnit.MINUTES);
            pool.shutdown();
            LOG.info("EVIDENCE flush-order tails {}: first {}, second {}", tailsFirst ? "before a later flush" : "after the flush", one, two);
            if (tailsFirst) {
                assertTrue(DEADLOCK.equals(one) || DEADLOCK.equals(two), "appending before a later flush deadlocks: " + one + ", " + two);
            } else {
                assertEquals("committed", one);
                assertEquals("committed", two);
            }
        }
    }

    @Test
    void boundedClaimsUnderTheGuardKeepEveryOrderingRule() throws Exception {
        Target target = new Target();
        Stats stats = new Stats();
        AtomicBoolean writing = new AtomicBoolean(true);
        List<String> users = new CopyOnWriteArrayList<>();
        List<String> sessions = new CopyOnWriteArrayList<>();
        ScheduledExecutorService late = Executors.newScheduledThreadPool(2);
        int writers = 6;
        int relays = 4;
        ExecutorService pool = Executors.newFixedThreadPool(writers + relays);
        List<Future<?>> futures = new ArrayList<>();
        for (int w = 0; w < writers; w++) {
            futures.add(pool.submit(() -> {
                try (Connection connection = jdbc()) {
                    connection.setAutoCommit(false);
                    while (writing.get()) {
                        workloadStep(connection, users, sessions, stats);
                    }
                }
                return null;
            }));
        }
        AtomicBoolean relaying = new AtomicBoolean(true);
        List<Future<?>> relayFutures = new ArrayList<>();
        for (int r = 0; r < relays; r++) {
            relayFutures.add(pool.submit(() -> {
                try (Connection connection = jdbc(); Connection marker = jdbc()) {
                    connection.setAutoCommit(false);
                    while (relaying.get()) {
                        if (!relay(connection, marker, target, stats, late)) {
                            Thread.sleep(20);
                        }
                    }
                }
                return null;
            }));
        }
        Thread.sleep(10_000);
        writing.set(false);
        for (Future<?> future : futures) {
            future.get(1, TimeUnit.MINUTES);
        }
        long deadline = System.currentTimeMillis() + 60_000;
        long nextDump = 0;
        while (outstanding() > 0 && System.currentTimeMillis() < deadline) {
            if (System.currentTimeMillis() > nextDump) {
                nextDump = System.currentTimeMillis() + 5_000;
                LOG.info("DRAIN outstanding {} claims {} sends {} busy {} blocked {} done {}", outstanding(), stats.claims.get(), stats.sends.get(),
                        stats.busy.get(), stats.blocked.get(), relayFutures.stream().filter(Future::isDone).count());
            }
            Thread.sleep(200);
        }
        relaying.set(false);
        for (Future<?> future : relayFutures) {
            future.get(1, TimeUnit.MINUTES);
        }
        pool.shutdown();
        late.shutdown();
        late.awaitTermination(1, TimeUnit.MINUTES);

        if (outstanding() > 0) {
            try (Connection connection = jdbc(); Statement statement = connection.createStatement();
                    ResultSet result = statement.executeQuery("SELECT d.grp, d.state, d.attempt, d.fence, now(), (SELECT string_agg(o.owner, ',') FROM p_owner o"
                            + " WHERE o.obligation = d.grp), (SELECT count(*) FROM p_owner o WHERE o.obligation = d.grp) FROM p_dispatch d LIMIT 20")) {
                while (result.next()) {
                    LOG.info("LEFTOVER {} {} {} fence {} now {} owners {} ({})", result.getObject(1), result.getString(2), result.getObject(3),
                            result.getTimestamp(4), result.getTimestamp(5), result.getString(6), result.getLong(7));
                }
            }
            LOG.info("LEFTOVER stats: busy {} blocked {} uncertain {} crashed {} sends {}", stats.busy.get(), stats.blocked.get(), stats.uncertain.get(),
                    stats.crashed.get(), stats.sends.get());
        }
        assertEquals(0, outstanding(), "every obligation was resolved");
        try (Connection connection = jdbc()) {
            Set<UUID> all = new HashSet<>();
            try (Statement statement = connection.createStatement(); ResultSet result = statement.executeQuery("SELECT id FROM p_outbox")) {
                while (result.next()) {
                    all.add(result.getObject(1, UUID.class));
                }
            }
            assertTrue(target.delivered.containsAll(all), "every obligation reached the target");
            Set<String> sealed = new HashSet<>();
            try (Statement statement = connection.createStatement();
                    ResultSet result = statement.executeQuery("SELECT sealed FROM p_outbox WHERE sealed IS NOT NULL")) {
                while (result.next()) {
                    sealed.addAll(List.of(result.getString(1).split(";")));
                }
            }
            assertTrue(target.sealed.containsAll(sealed), "every sealed value reached the target");
            Map<String, Long> current = new HashMap<>();
            try (Statement statement = connection.createStatement(); ResultSet result = statement.executeQuery("SELECT owner, version FROM p_entity")) {
                while (result.next()) {
                    current.put(result.getString(1), result.getLong(2));
                }
            }
            for (String owner : target.applied.keySet()) {
                if (current.containsKey(owner)) {
                    assertEquals(current.get(owner), target.applied.get(owner), "the target holds the current state of " + owner);
                } else {
                    assertTrue(target.deleted.contains(owner), "the target removed " + owner);
                }
            }
            for (String owner : current.keySet()) {
                assertTrue(target.applied.containsKey(owner), "the target holds " + owner);
            }
            LOG.info("EVIDENCE claims: {} obligations from {} writes, {} sealed values, {} entities; {} sends, claim size mean {} max {} (limit {}),"
                    + " deferred busy {}, deferred by an open attempt {}, uncertain {}, crashed after reserving {}, late deliveries rejected {} accepted {},"
                    + " claim median {} us p99 {} us; violations {}",
                    all.size(), stats.writes.get(), sealed.size(), current.size(), stats.sends.get(), String.format("%.2f", stats.claimed.get() / (double) Math.max(1, stats.claims.get())),
                    stats.maxClaim.get(), CLAIM_LIMIT, stats.busy.get(), stats.blocked.get(), stats.uncertain.get(), stats.crashed.get(), target.lateRejected.get(),
                    target.lateAccepted.get(), stats.claimLatency.percentile(50), stats.claimLatency.percentile(99), target.violations);
        }
        assertTrue(target.violations.isEmpty(), "no regression, resurrection or session before its user: " + target.violations);
        assertTrue(stats.maxClaim.get() <= CLAIM_LIMIT);
        assertTrue(stats.uncertain.get() > 0 && stats.crashed.get() > 0 && target.lateRejected.get() > 0, "the run exercised open attempts");
    }

    // -------------------------------------------------------------------- writers

    private static void seed(int users, int sessionsPerUser) throws SQLException {
        try (Connection connection = jdbc(); PreparedStatement insert = connection.prepareStatement("INSERT INTO p_entity VALUES (?, ?, ?, 1)")) {
            for (int u = 0; u < users; u++) {
                insert.setString(1, user(u));
                insert.setString(2, "user");
                insert.setString(3, null);
                insert.addBatch();
                for (int s = 0; s < sessionsPerUser; s++) {
                    insert.setString(1, session(u, s));
                    insert.setString(2, "session");
                    insert.setString(3, user(u));
                    insert.addBatch();
                }
            }
            insert.executeBatch();
        }
    }

    private static String user(int u) {
        return String.format("u%03d", u);
    }

    private static String session(int u, int s) {
        return String.format("s%03d-%d", u, s);
    }

    private static Load writeLoad(Scheme scheme, boolean hot, int threads, int perThread) throws Exception {
        Load total = new Load();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<Load>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            int thread = t;
            futures.add(pool.submit(() -> {
                Load load = new Load();
                try (Connection connection = jdbc()) {
                    connection.setAutoCommit(false);
                    for (int i = 0; i < perThread; i++) {
                        ThreadLocalRandom random = ThreadLocalRandom.current();
                        int u = hot ? 0 : random.nextInt(50);
                        TreeSet<String> owners = new TreeSet<>();
                        Set<String> dependencies = new TreeSet<>();
                        if (random.nextBoolean()) {
                            owners.add(user(u));
                        } else {
                            owners.add(session(u, hot ? thread % 4 : random.nextInt(4)));
                            dependencies.add(user(u));
                        }
                        writeWithRetry(connection, scheme, owners, dependencies, "snapshot", load);
                    }
                }
                return load;
            }));
        }
        for (Future<Load> future : futures) {
            total.add(future.get(5, TimeUnit.MINUTES));
        }
        pool.shutdown();
        return total;
    }

    /** One captured transaction: the business writes in canonical order, flushed, then the obligation; chains append their tails last. */
    private static void writeWithRetry(Connection connection, Scheme scheme, TreeSet<String> owners, Set<String> dependencies, String kind, Load load)
            throws SQLException {
        while (true) {
            long start = System.nanoTime();
            try {
                int rows = 0;
                for (String owner : owners) {
                    business(connection, owner);
                }
                UUID id = UUID.randomUUID();
                rows += obligation(connection, id, owners, dependencies, kind);
                if (scheme == Scheme.CHAINS) {
                    for (String owner : owners) {
                        rows += append(connection, owner, id, load);
                    }
                }
                connection.commit();
                load.record(System.nanoTime() - start, rows);
                return;
            } catch (SQLException e) {
                connection.rollback();
                if (!DEADLOCK.equals(e.getSQLState())) {
                    throw e;
                }
                load.deadlocks++;
            }
        }
    }

    private static void business(Connection connection, String owner) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement(
                "INSERT INTO p_entity VALUES (?, 'other', NULL, 1) ON CONFLICT (owner) DO UPDATE SET version = p_entity.version + 1")) {
            update.setString(1, owner);
            update.executeUpdate();
        }
    }

    private static int obligation(Connection connection, UUID id, Collection<String> owners, Collection<String> dependencies, String kind) throws SQLException {
        return obligation(connection, id, owners, dependencies, kind, null);
    }

    /** Sealed values stand for the items that cannot be read again (R-SPI-75); {@code end:} ones for a logout or deletion. */
    private static int obligation(Connection connection, UUID id, Collection<String> owners, Collection<String> dependencies, String kind, String sealed)
            throws SQLException {
        int rows = 0;
        try (PreparedStatement outbox = connection.prepareStatement("INSERT INTO p_outbox (id, grp, kind, sealed) VALUES (?, ?, ?, ?)");
                PreparedStatement owner = connection.prepareStatement("INSERT INTO p_owner VALUES (?, ?)");
                PreparedStatement dispatch = connection.prepareStatement("INSERT INTO p_dispatch (grp, state) VALUES (?, 'PENDING')")) {
            outbox.setObject(1, id);
            outbox.setObject(2, id);
            outbox.setString(3, kind);
            outbox.setString(4, sealed);
            rows += outbox.executeUpdate();
            Set<String> referenced = new TreeSet<>(owners);
            referenced.addAll(dependencies);
            for (String name : referenced) {
                owner.setString(1, name);
                owner.setObject(2, id);
                owner.addBatch();
            }
            for (int count : owner.executeBatch()) {
                rows += count;
            }
            dispatch.setObject(1, id);
            rows += dispatch.executeUpdate();
        }
        return rows;
    }

    /** Appends to the owner's tail with a conditional update against the observed predecessor and a unique key for the first insertion. */
    private static int append(Connection connection, String owner, UUID id, Load load) throws SQLException {
        int rows = 0;
        try (PreparedStatement first = connection.prepareStatement("INSERT INTO p_tail VALUES (?, NULL, 0) ON CONFLICT (owner) DO NOTHING");
                PreparedStatement read = connection.prepareStatement("SELECT last, version FROM p_tail WHERE owner = ?");
                PreparedStatement update = connection.prepareStatement("UPDATE p_tail SET last = ?, version = version + 1 WHERE owner = ? AND version = ?");
                PreparedStatement link = connection.prepareStatement("INSERT INTO p_link VALUES (?, ?, ?)")) {
            first.setString(1, owner);
            rows += first.executeUpdate();
            while (true) {
                read.setString(1, owner);
                UUID last;
                long version;
                try (ResultSet result = read.executeQuery()) {
                    result.next();
                    last = result.getObject(1, UUID.class);
                    version = result.getLong(2);
                }
                update.setObject(1, id);
                update.setString(2, owner);
                update.setLong(3, version);
                if (update.executeUpdate() == 1) {
                    rows++;
                    link.setObject(1, id);
                    link.setString(2, owner);
                    link.setObject(3, last);
                    rows += link.executeUpdate();
                    return rows;
                }
                load.retries++;
            }
        }
    }

    private static List<UUID> chain(Connection connection, String owner) throws SQLException {
        List<UUID> chain = new ArrayList<>();
        UUID next;
        try (PreparedStatement tail = connection.prepareStatement("SELECT last FROM p_tail WHERE owner = ?")) {
            tail.setString(1, owner);
            try (ResultSet result = tail.executeQuery()) {
                next = result.next() ? result.getObject(1, UUID.class) : null;
            }
        }
        try (PreparedStatement link = connection.prepareStatement("SELECT predecessor FROM p_link WHERE obligation = ? AND owner = ?")) {
            while (next != null && chain.size() <= 100_000) {
                chain.add(next);
                link.setObject(1, next);
                link.setString(2, owner);
                try (ResultSet result = link.executeQuery()) {
                    next = result.next() ? result.getObject(1, UUID.class) : null;
                }
            }
        }
        return chain;
    }

    /** One random Keycloak-like write: create, change, delete or log out, each with its obligation in the same transaction. */
    private static void workloadStep(Connection connection, List<String> users, List<String> sessions, Stats stats) throws SQLException {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        int choice = users.size() < 5 ? 0 : random.nextInt(100);
        try {
            if (choice < 10) {
                String user = "u-" + UUID.randomUUID();
                execute(connection, "INSERT INTO p_entity VALUES (?, 'user', NULL, 1)", user);
                obligation(connection, UUID.randomUUID(), List.of(user), List.of(), "snapshot");
                connection.commit();
                users.add(user);
            } else if (choice < 40) {
                String user = users.get(random.nextInt(users.size()));
                if (execute(connection, "UPDATE p_entity SET version = version + 1 WHERE owner = ?", user) == 0) {
                    connection.rollback();
                    return;
                }
                obligation(connection, UUID.randomUUID(), List.of(user), List.of(), "snapshot");
                connection.commit();
            } else if (choice < 60) {
                String user = users.get(random.nextInt(users.size()));
                try (PreparedStatement share = connection.prepareStatement("SELECT 1 FROM p_entity WHERE owner = ? FOR SHARE")) {
                    share.setString(1, user);
                    try (ResultSet result = share.executeQuery()) {
                        if (!result.next()) {
                            connection.rollback();
                            return;
                        }
                    }
                }
                String session = "s-" + UUID.randomUUID();
                execute(connection, "INSERT INTO p_entity VALUES (?, 'session', ?, 1)", session, user);
                obligation(connection, UUID.randomUUID(), List.of(session), List.of(user), "snapshot");
                connection.commit();
                sessions.add(session);
            } else if (choice < 90 && !sessions.isEmpty()) {
                String session = sessions.get(random.nextInt(sessions.size()));
                String user = parent(connection, session);
                if (user == null || execute(connection, "UPDATE p_entity SET version = version + 1 WHERE owner = ?", session) == 0) {
                    connection.rollback();
                    return;
                }
                // some updates also revoke a token, an insert-only sealed value
                obligation(connection, UUID.randomUUID(), List.of(session), List.of(user), "snapshot", random.nextInt(5) == 0 ? "revoke:" + UUID.randomUUID() : null);
                connection.commit();
            } else if (choice < 97 && !sessions.isEmpty()) {
                String session = sessions.get(random.nextInt(sessions.size()));
                String user = parent(connection, session);
                if (user == null || execute(connection, "DELETE FROM p_entity WHERE owner = ?", session) == 0) {
                    connection.rollback();
                    return;
                }
                obligation(connection, UUID.randomUUID(), List.of(session), List.of(user), "logout", "end:" + session);
                connection.commit();
            } else {
                String user = users.get(random.nextInt(users.size()));
                if (execute(connection, "UPDATE p_entity SET version = version + 1 WHERE owner = ?", user) == 0) {
                    connection.rollback();
                    return;
                }
                List<String> owners = new ArrayList<>(List.of(user));
                try (PreparedStatement children = connection.prepareStatement("DELETE FROM p_entity WHERE parent = ? RETURNING owner")) {
                    children.setString(1, user);
                    try (ResultSet result = children.executeQuery()) {
                        while (result.next()) {
                            owners.add(result.getString(1));
                        }
                    }
                }
                execute(connection, "DELETE FROM p_entity WHERE owner = ?", user);
                obligation(connection, UUID.randomUUID(), owners, List.of(), "deletion",
                        String.join(";", owners.stream().map(owner -> "end:" + owner).toList()));
                connection.commit();
            }
            stats.writes.incrementAndGet();
        } catch (SQLException e) {
            connection.rollback();
            if (!DEADLOCK.equals(e.getSQLState())) {
                throw e;
            }
        }
    }

    private static String parent(Connection connection, String session) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("SELECT parent FROM p_entity WHERE owner = ?")) {
            select.setString(1, session);
            try (ResultSet result = select.executeQuery()) {
                return result.next() ? result.getString(1) : null;
            }
        }
    }

    private static int execute(Connection connection, String sql, Object... parameters) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            return statement.executeUpdate();
        }
    }

    // -------------------------------------------------------------------- the relay with bounded claims

    /**
     * One claim, reservation and guarded send. Returns false when no work was found. The claim reserves at most {@link #CLAIM_LIMIT} due
     * obligations that share an owner with a candidate, skipping locked ones; the send takes the owners' rows in canonical order without
     * waiting, rechecks that no other unexpired attempt in flight covers any of them, marks its own attempt in flight from a second
     * connection while it holds the guard and sends their current state, users before sessions. A reservation that has not been sent
     * does not block another sender: deferring to it made two overlapping reservations cancel each other forever.
     */
    private static boolean relay(Connection connection, Connection marker, Target target, Stats stats, ScheduledExecutorService late)
            throws Exception {
        long claimStart = System.nanoTime();
        Timestamp now = new Timestamp(System.currentTimeMillis());
        // an index seek from a random key spreads the relays without sorting the backlog
        UUID candidate = candidate(connection, now, UUID.randomUUID());
        if (candidate == null) {
            candidate = candidate(connection, now, new UUID(0, 0));
        }
        if (candidate == null) {
            connection.commit();
            return false;
        }
        List<UUID> claim = new ArrayList<>(List.of(candidate));
        Array owners = connection.createArrayOf("text", owners(connection, List.of(candidate)).toArray());
        try (PreparedStatement select = connection.prepareStatement("SELECT d.grp FROM p_dispatch d WHERE d.grp <> ?"
                + " AND (d.state = 'PENDING' OR (d.state IN ('RESERVED', 'INFLIGHT') AND d.fence < ?))"
                + " AND EXISTS (SELECT 1 FROM p_owner o WHERE o.obligation = d.grp AND o.owner = ANY (?)) ORDER BY d.grp LIMIT ? FOR UPDATE OF d SKIP LOCKED")) {
            select.setObject(1, candidate);
            select.setTimestamp(2, now);
            select.setArray(3, owners);
            select.setInt(4, CLAIM_LIMIT - 1);
            try (ResultSet result = select.executeQuery()) {
                while (result.next()) {
                    claim.add(result.getObject(1, UUID.class));
                }
            }
        }
        TreeSet<String> all = owners(connection, claim);
        UUID attempt = UUID.randomUUID();
        long fence = System.currentTimeMillis() + FENCE_MILLIS;
        Array claimed = connection.createArrayOf("uuid", claim.toArray());
        try (PreparedStatement reserve = connection.prepareStatement("UPDATE p_dispatch SET state = 'RESERVED', attempt = ?, fence = ?, version = version + 1 WHERE grp = ANY (?)")) {
            reserve.setObject(1, attempt);
            reserve.setTimestamp(2, new Timestamp(fence));
            reserve.setArray(3, claimed);
            reserve.executeUpdate();
        }
        connection.commit();
        stats.claims.incrementAndGet();
        stats.claimed.addAndGet(claim.size());
        stats.maxClaim.accumulateAndGet(claim.size(), Math::max);
        stats.claimLatency.record(System.nanoTime() - claimStart, 0);
        if (ThreadLocalRandom.current().nextInt(100) < 2) {
            stats.crashed.incrementAndGet();
            return true;
        }

        Map<String, Long> state = new HashMap<>();
        Map<String, String> kinds = new HashMap<>();
        try {
            try (PreparedStatement guard = connection.prepareStatement("SELECT owner, kind, version FROM p_entity WHERE owner = ANY (?) ORDER BY owner FOR UPDATE NOWAIT")) {
                guard.setArray(1, connection.createArrayOf("text", all.toArray()));
                try (ResultSet result = guard.executeQuery()) {
                    while (result.next()) {
                        state.put(result.getString(1), result.getLong(3));
                        kinds.put(result.getString(1), result.getString(2));
                    }
                }
            }
        } catch (SQLException e) {
            if (!LOCK_NOT_AVAILABLE.equals(e.getSQLState())) {
                throw e;
            }
            connection.rollback();
            cancel(connection, attempt);
            stats.busy.incrementAndGet();
            return true;
        }
        try (PreparedStatement recheck = connection.prepareStatement("SELECT count(*) FROM p_dispatch d JOIN p_owner o ON o.obligation = d.grp"
                + " WHERE o.owner = ANY (?) AND d.state = 'INFLIGHT' AND d.attempt <> ? AND d.fence >= ?");
                PreparedStatement own = connection.prepareStatement("SELECT count(*) FROM p_dispatch WHERE attempt = ?")) {
            recheck.setArray(1, connection.createArrayOf("text", all.toArray()));
            recheck.setObject(2, attempt);
            recheck.setTimestamp(3, new Timestamp(System.currentTimeMillis()));
            own.setObject(1, attempt);
            long others = count(recheck);
            if (others > 0 || count(own) != claim.size() || System.currentTimeMillis() >= fence - 300) {
                connection.rollback();
                cancel(connection, attempt);
                stats.blocked.incrementAndGet();
                return true;
            }
        }
        List<String> order = new ArrayList<>(all);
        order.sort((a, b) -> Boolean.compare(!"user".equals(kinds.getOrDefault(a, a.startsWith("u") ? "user" : "session")),
                !"user".equals(kinds.getOrDefault(b, b.startsWith("u") ? "user" : "session"))));
        LinkedHashMap<String, Long> batch = new LinkedHashMap<>();
        for (String owner : order) {
            batch.put(owner, state.get(owner));
        }
        Map<String, String> parents = new HashMap<>();
        for (String owner : order) {
            if (state.containsKey(owner) && "session".equals(kinds.get(owner))) {
                parents.put(owner, parent(connection, owner));
            }
        }
        List<String> sealed = new ArrayList<>();
        try (PreparedStatement select = connection.prepareStatement("SELECT sealed FROM p_outbox WHERE grp = ANY (?) AND sealed IS NOT NULL")) {
            select.setArray(1, claimed);
            try (ResultSet result = select.executeQuery()) {
                while (result.next()) {
                    sealed.addAll(List.of(result.getString(1).split(";")));
                }
            }
        }
        Send send = new Send(batch, parents, sealed, Set.copyOf(claim), fence - 200);
        try (PreparedStatement inFlight = marker.prepareStatement("UPDATE p_dispatch SET state = 'INFLIGHT', version = version + 1 WHERE attempt = ?")) {
            inFlight.setObject(1, attempt);
            inFlight.executeUpdate();
        }
        stats.sends.incrementAndGet();
        if (ThreadLocalRandom.current().nextInt(100) < 15) {
            stats.uncertain.incrementAndGet();
            connection.commit();
            late.schedule(() -> target.apply(send, true), ThreadLocalRandom.current().nextLong(2 * FENCE_MILLIS), TimeUnit.MILLISECONDS);
            return true;
        }
        if (target.apply(send, false)) {
            try (PreparedStatement resolve = connection.prepareStatement("DELETE FROM p_dispatch WHERE attempt = ?")) {
                resolve.setObject(1, attempt);
                resolve.executeUpdate();
            }
        }
        connection.commit();
        return true;
    }

    private static UUID candidate(Connection connection, Timestamp now, UUID from) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("SELECT grp FROM p_dispatch WHERE grp >= ?"
                + " AND (state = 'PENDING' OR (state IN ('RESERVED', 'INFLIGHT') AND fence < ?)) ORDER BY grp LIMIT 1 FOR UPDATE SKIP LOCKED")) {
            select.setObject(1, from);
            select.setTimestamp(2, now);
            try (ResultSet result = select.executeQuery()) {
                return result.next() ? result.getObject(1, UUID.class) : null;
            }
        }
    }

    private static TreeSet<String> owners(Connection connection, List<UUID> obligations) throws SQLException {
        TreeSet<String> owners = new TreeSet<>();
        try (PreparedStatement select = connection.prepareStatement("SELECT owner FROM p_owner WHERE obligation = ANY (?)")) {
            select.setArray(1, connection.createArrayOf("uuid", obligations.toArray()));
            try (ResultSet result = select.executeQuery()) {
                while (result.next()) {
                    owners.add(result.getString(1));
                }
            }
        }
        return owners;
    }

    private static void cancel(Connection connection, UUID attempt) throws SQLException {
        execute(connection, "UPDATE p_dispatch SET state = 'PENDING', attempt = NULL, fence = NULL, version = version + 1 WHERE attempt = ? AND state = 'RESERVED'",
                attempt);
        connection.commit();
    }

    private static long count(PreparedStatement statement) throws SQLException {
        try (ResultSet result = statement.executeQuery()) {
            result.next();
            return result.getLong(1);
        }
    }

    private static long outstanding() throws SQLException {
        try (Connection connection = jdbc(); Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery("SELECT count(*) FROM p_dispatch")) {
            result.next();
            return result.getLong(1);
        }
    }

    private static Connection jdbc() throws SQLException {
        return DriverManager.getConnection(database.getJdbcUrl(), DATABASE, password);
    }

    // -------------------------------------------------------------------- the simulated target

    /** The current state of each owner, absent for a deleted one, and the obligations it resolves. */
    private record Send(LinkedHashMap<String, Long> states, Map<String, String> parents, List<String> sealed, Set<UUID> obligations, long deadline) {
    }

    /** Applies a send atomically before its deadline and records every ordering violation. */
    private static final class Target {
        final Map<String, Long> applied = new HashMap<>();
        final Set<String> deleted = new HashSet<>();
        final Set<UUID> delivered = ConcurrentHashMap.newKeySet();
        final Set<String> sealed = ConcurrentHashMap.newKeySet();
        final List<String> violations = Collections.synchronizedList(new ArrayList<>());
        final AtomicLong lateRejected = new AtomicLong();
        final AtomicLong lateAccepted = new AtomicLong();

        synchronized boolean apply(Send send, boolean lateDelivery) {
            if (System.currentTimeMillis() > send.deadline) {
                if (lateDelivery) {
                    lateRejected.incrementAndGet();
                }
                return false;
            }
            if (lateDelivery) {
                lateAccepted.incrementAndGet();
            }
            for (Map.Entry<String, Long> entry : send.states.entrySet()) {
                String owner = entry.getKey();
                Long version = entry.getValue();
                if (version == null) {
                    applied.remove(owner);
                    deleted.add(owner);
                    continue;
                }
                if (deleted.contains(owner)) {
                    violations.add("resurrected " + owner);
                }
                Long previous = applied.get(owner);
                if (previous != null && version < previous) {
                    violations.add("regressed " + owner + " from " + previous + " to " + version);
                }
                String parent = send.parents.get(owner);
                if (parent != null && !applied.containsKey(parent)) {
                    violations.add("session " + owner + " before its user " + parent);
                }
                applied.put(owner, version);
            }
            // the terminal items of the claimed entries follow the state read after all of them were written (R-SPI-77)
            for (String value : send.sealed) {
                if (value.startsWith("end:")) {
                    String owner = value.substring(4);
                    if (send.states.get(owner) != null) {
                        violations.add("ended " + owner + " while sending its state");
                    }
                    applied.remove(owner);
                    deleted.add(owner);
                }
                sealed.add(value);
            }
            delivered.addAll(send.obligations);
            return true;
        }
    }

    private static final class Stats {
        final AtomicLong writes = new AtomicLong();
        final AtomicLong claims = new AtomicLong();
        final AtomicLong claimed = new AtomicLong();
        final AtomicLong maxClaim = new AtomicLong();
        final AtomicLong sends = new AtomicLong();
        final AtomicLong busy = new AtomicLong();
        final AtomicLong blocked = new AtomicLong();
        final AtomicLong uncertain = new AtomicLong();
        final AtomicLong crashed = new AtomicLong();
        final Load claimLatency = new Load();
    }

    private static final class Load {
        final List<Long> nanos = new ArrayList<>();
        long transactions;
        long rows;
        long retries;
        long deadlocks;

        synchronized void record(long elapsed, int written) {
            nanos.add(elapsed);
            transactions++;
            rows += written;
        }

        synchronized void add(Load other) {
            nanos.addAll(other.nanos);
            transactions += other.transactions;
            rows += other.rows;
            retries += other.retries;
            deadlocks += other.deadlocks;
        }

        synchronized long percentile(int percentile) {
            if (nanos.isEmpty()) {
                return -1;
            }
            List<Long> sorted = new ArrayList<>(nanos);
            Collections.sort(sorted);
            return TimeUnit.NANOSECONDS.toMicros(sorted.get(Math.min(sorted.size() - 1, sorted.size() * percentile / 100)));
        }
    }
}
