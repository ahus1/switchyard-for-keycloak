// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jakarta.persistence.EntityManager;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.common.RoutingDecision;
import org.keycloak.switchyard.spi.apply.CrossingRefusals;
import org.keycloak.switchyard.spi.store.DispatchStore;
import org.keycloak.switchyard.spi.store.DispatchStore.Candidate;
import org.keycloak.switchyard.spi.store.DispatchStore.ClaimResult;
import org.keycloak.switchyard.spi.store.DispatchStore.NewObligation;
import org.keycloak.switchyard.spi.store.DispatchStore.Queued;
import org.keycloak.switchyard.spi.store.DispatchStore.Replaceable;
import org.keycloak.switchyard.spi.store.StateStore;
import org.keycloak.switchyard.spi.store.StateStore.Site;
import org.keycloak.switchyard.spi.store.SwitchyardJpaEntityProviderFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.switchyardforkeycloak.spi.store.Buckets;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The recovery cost of the extension's outbox on PostgreSQL (T-436, D-358, D-359, D-362, D-363, D-364, D-405): two Hibernate session factories act as
 * two nodes on the changelog's schema and run the production {@link DispatchStore} behind a backlog of millions of obligations.
 * It compares one with 64 buckets, each timestamp index on its own, capture alone with catch-up on one, two and four delivery slots, the scan's
 * fairness across buckets, the sweep of an obsolete queue behind a long prefix of dead letters, and the index use of settling at recording and
 * of the catch-up as the outbox grows. Each case logs {@code EVIDENCE} lines for
 * the plan and asserts only correctness, not timings.
 * <p>
 * {@code -Dswitchyard.cost.rows} sets the backlog behind the measurements (default 200,000), and {@code -Dswitchyard.cost.fsync=on} flushes
 * each commit to disk; the plan records a run with 2,000,000.
 */
class RecoveryCostIT {

    private static final Logger LOG = LoggerFactory.getLogger(RecoveryCostIT.class);
    private static final String DATABASE = "cost";
    private static final ClusterName SOURCE = ClusterName.BLUE;
    private static final String EPOCH = "33333333-3333-3333-3333-333333333333";
    private static final String OLD_QUEUE = "44444444-4444-4444-4444-444444444444";
    private static final String NEW_QUEUE = "55555555-5555-5555-5555-555555555555";
    private static final int ROWS = Integer.getInteger("switchyard.cost.rows", 200_000);
    private static final int WRITERS_PER_NODE = Integer.getInteger("switchyard.cost.writers", 4);
    private static final int WRITES_PER_WRITER = Integer.getInteger("switchyard.cost.writes", 500);
    /** Every writer and up to four slots of a node hold a connection at once, so the pool only measures its acquisition, not waits for it. */
    private static final int POOL = WRITERS_PER_NODE + 4;
    private static final int CLAIM_LIMIT = 16;
    private static final int PAGE = 16;
    private static final long FENCE_MILLIS = 60_000;
    private static final long SEND_MILLIS = 5;
    /** Writes per second across both nodes while a backlog is caught up, for 10 seconds. */
    private static final int CATCH_UP_RATE = 100;
    private static final String DUE = "idx_switchyard_dispatch_due";
    private static final String OLDEST = "idx_switchyard_outbox_oldest";
    private static final Pattern BUFFERS = Pattern.compile("Buffers: shared hit=(\\d+)(?: read=(\\d+))?");

    private static PostgreSQLContainer database;
    private static String password;
    private static SessionFactory nodeA;
    private static SessionFactory nodeB;
    private static final Map<String, String> INDEXES = new ConcurrentHashMap<>();
    private static final List<String> SCANS = new ArrayList<>();

    @BeforeAll
    static void start() throws Exception {
        E2eSettings settings = E2eSettings.load();
        password = Secrets.generate().databasePassword();
        database = new PostgreSQLContainer(DockerImageName.parse(settings.postgresImage()).asCompatibleSubstituteFor("postgres"))
                .withDatabaseName(DATABASE)
                .withUsername(DATABASE)
                .withPassword(password)
                // without fsync, as the other fixtures run, so the disk's flush does not hide contention; a checkpoint in the middle of a run
                // would dominate its WAL, so each variant starts after one of its own
                .withCommand("postgres", "-c", "fsync=" + System.getProperty("switchyard.cost.fsync", "off"), "-c", "max_wal_size=8GB", "-c",
                        "checkpoint_timeout=1h", "-c", "shared_buffers=512MB");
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
        inTransaction(nodeA, em -> StateStore.commit(em, new RoutingDecision(2, SOURCE, CaptureState.RECORDING, CaptureRoute.PROXY, EPOCH, null, null,
                null), Site.COMMIT, SOURCE, 1));
        try (Connection connection = jdbc(); Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("SELECT indexname, indexdef FROM pg_indexes WHERE indexname IN ('" + DUE + "', '" + OLDEST
                        + "')")) {
            while (rows.next()) {
                INDEXES.put(rows.getString(1), rows.getString(2));
            }
        }
        assertEquals(2, INDEXES.size(), INDEXES.toString());
        // the trigger maps the production bucket into one of the given count, so both variants pay for it alike
        sql("CREATE FUNCTION switchyard_buckets() RETURNS trigger AS $$ BEGIN NEW.bucket := NEW.bucket % TG_ARGV[0]::int; RETURN NEW; END $$"
                + " LANGUAGE plpgsql");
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

    @BeforeEach
    void reset() throws SQLException {
        sql("TRUNCATE SWITCHYARD_OWNER, SWITCHYARD_OUTBOX, SWITCHYARD_DISPATCH, SWITCHYARD_RECEIPT, SWITCHYARD_RELEASE");
        layout(Buckets.COUNT, true, true);
    }

    /** D-363: one against 64 buckets, and each timestamp index on its own, for the same writes behind the same backlog. */
    @Test
    void writesCompareAcrossBucketsAndTimestampIndexes() throws Exception {
        // a discarded round, so that the first variant does not pay for the warm-up
        prefill(Math.min(ROWS, 20_000), "PENDING");
        write(0, 0, false);
        for (int buckets : List.of(Buckets.COUNT, 1)) {
            for (String variant : List.of("both", "due only", "oldest only", "neither")) {
                reset();
                layout(buckets, !variant.equals("oldest only") && !variant.equals("neither"),
                        !variant.equals("due only") && !variant.equals("neither"));
                prefill(ROWS, "PENDING");
                Load load = write(0, 0, false);
                String plans = variant.equals("both") ? " " + probes() : "";
                LOG.info("EVIDENCE writes buckets={} indexes={} backlog={} {}{}", buckets, variant, ROWS, load, plans);
            }
        }
    }

    /**
     * D-362, D-364: paced writes alone behind an absent standby, then the same writes while one, two and four slots on each node catch up with
     * a backlog, each until it is empty.
     */
    @Test
    void catchUpComparesOneTwoAndFourSlotsAgainstCaptureAlone() throws Exception {
        int backlog = Math.min(ROWS, 5_000);
        prefill(backlog, "PENDING");
        LOG.info("EVIDENCE capture-only backlog={} {}", backlog, write(0, CATCH_UP_RATE, false));
        for (int slots : List.of(1, 2, 4)) {
            reset();
            prefill(backlog, "PENDING");
            Load load = write(slots, CATCH_UP_RATE, true);
            LOG.info("EVIDENCE catch-up slots={} per node, backlog={} {}", slots, backlog, load);
            assertEquals(0, load.backlogAtEnd(), "the slots empty the outbox");
            assertOrphanFree();
        }
    }

    /**
     * Equal timestamps in every bucket, a rotating start staggered across nodes and retries rescheduled behind them: every group is delivered
     * exactly once within a bounded number of scans, and the oldest pending age follows the slowest bucket.
     */
    @Test
    void scansReachEveryBucketWithEqualTimestampsAndRetries() throws Exception {
        long at = System.currentTimeMillis() - 60_000;
        Set<String> groups = ConcurrentHashMap.newKeySet();
        for (int i = 0; i < Buckets.COUNT * 20; i++) {
            String group = UUID.randomUUID().toString();
            groups.add(group);
            inTransaction(nodeA, em -> {
                DispatchStore.record(em, SOURCE, EPOCH, group, List.of(obligation("user:" + group, null)), at, at);
                return null;
            });
        }
        Map<String, Integer> delivered = new ConcurrentHashMap<>();
        Map<Short, Integer> firstScan = new ConcurrentHashMap<>();
        Set<String> failed = ConcurrentHashMap.newKeySet();
        AtomicInteger retries = new AtomicInteger();
        int scans = 0;
        long oldestBefore = summary().oldestPendingCreatedAt();
        int[] cursor = {0, Buckets.COUNT / 2};
        while (!delivered.keySet().containsAll(groups) && scans < 2_000) {
            for (int n = 0; n < 2; n++) {
                SessionFactory node = n == 0 ? nodeA : nodeB;
                long now = System.currentTimeMillis();
                int from = cursor[n];
                List<Candidate> page = inTransaction(node, em -> DispatchStore.candidates(em, SOURCE, EPOCH, from, now, PAGE));
                scans++;
                for (Candidate candidate : page) {
                    firstScan.putIfAbsent(candidate.bucket(), scans);
                    cursor[n] = Math.floorMod(candidate.bucket() + 1, Buckets.COUNT);
                    ClaimResult claimed = inTransaction(node, em -> DispatchStore.claim(em, candidate.groupId(), SOURCE, EPOCH, now,
                            now + FENCE_MILLIS, CaptureRoute.DIRECT, null, CLAIM_LIMIT));
                    if (claimed.claim() == null) {
                        continue;
                    }
                    inTransaction(node, em -> DispatchStore.markInFlight(em, claimed.claim()));
                    // a tenth fails once and comes back half a second later behind its bucket's equal timestamps
                    if (ThreadLocalRandom.current().nextInt(10) == 0 && failed.addAll(claimed.claim().groupIds())) {
                        retries.incrementAndGet();
                        inTransaction(node, em -> DispatchStore.failed(em, claimed.claim().attemptId(), claimed.claim().groupIds(), now + 500, "test",
                                now, false));
                        continue;
                    }
                    inTransaction(node, em -> DispatchStore.retired(em, claimed.claim().attemptId(), claimed.claim().groupIds(), System.currentTimeMillis()));
                    claimed.claim().groupIds().forEach(group -> delivered.merge(group, 1, Integer::sum));
                }
                if (page.isEmpty()) {
                    Thread.sleep(50);
                }
            }
        }
        assertEquals(groups.size(), delivered.size());
        assertTrue(delivered.values().stream().allMatch(count -> count == 1), "every group retired exactly once: " + delivered.values().stream()
                .filter(count -> count != 1).count());
        assertEquals(Buckets.COUNT, firstScan.size(), "every bucket was scanned");
        assertEquals(0, rows("SWITCHYARD_DISPATCH") + rows("SWITCHYARD_OUTBOX") + rows("SWITCHYARD_OWNER"));
        LOG.info("EVIDENCE fairness groups={} equal createdAt, buckets={}, retries={}, scans of {} to deliver all={}, last bucket first reached at scan {},"
                + " oldest pending age before {} ms", groups.size(), Buckets.COUNT, retries.get(), PAGE, scans,
                firstScan.values().stream().mapToInt(Integer::intValue).max().orElseThrow(), System.currentTimeMillis() - oldestBefore);
    }

    /** A sweep of an obsolete queue behind a long prefix of dead letters: the time to reschedule its first and last entries. */
    @Test
    void anObsoleteQueueIsRescheduledBehindALongPrefixOfDeadLetters() throws Exception {
        for (int dead : List.of(1_000, 100_000)) {
            reset();
            prefill(ROWS, "QUEUED");
            sql("UPDATE SWITCHYARD_DISPATCH SET STATE = 'DEAD_LETTER', DUE_AT = NULL, INCARNATION = NULL, REASON = 'test'"
                    + " WHERE GROUP_ID IN (SELECT GROUP_ID FROM SWITCHYARD_OUTBOX ORDER BY CREATED_AT LIMIT " + dead + ")");
            sql("VACUUM ANALYZE");
            long summarizing = System.nanoTime();
            OutboxSummary summary = summary();
            long summarized = millisSince(summarizing);
            assertEquals(dead, summary.deadLetters());

            long sweeping = System.nanoTime();
            long first = -1;
            String after = null;
            int rescheduled = 0;
            int pages = 0;
            while (true) {
                String position = after;
                List<Queued> page = inTransaction(nodeA, em -> DispatchStore.obsoleteQueued(em, SOURCE, EPOCH, NEW_QUEUE, position, 500));
                if (page.isEmpty()) {
                    break;
                }
                long now = System.currentTimeMillis();
                rescheduled += inTransaction(nodeA, em -> DispatchStore.reschedule(em, page, now));
                pages++;
                if (first < 0) {
                    first = millisSince(sweeping);
                }
                after = page.getLast().groupId();
            }
            long last = millisSince(sweeping);
            assertEquals(ROWS - dead, rescheduled);
            assertEquals(dead, rows("SWITCHYARD_DISPATCH WHERE STATE = 'DEAD_LETTER'"));
            long scanning = System.nanoTime();
            List<String> due = inTransaction(nodeB, em -> DispatchStore.due(em, SOURCE, EPOCH, 0, System.currentTimeMillis(), PAGE));
            LOG.info("EVIDENCE sweep queued={} deadLetters={} summary {} ms (limit 100000), first page rescheduled after {} ms, last after {} ms in {}"
                    + " pages of 500; first due scan after the sweep {} ms, {} candidates", ROWS - dead, dead, summarized, first, last, pages,
                    millisSince(scanning), due.size());
            assertEquals(PAGE, due.size());
        }
    }

    /**
     * D-405: settling at recording reads {@code replaceable} by owner key for every user and session it records, and the catch-up runs the due
     * scan past retrying groups and dead letters and claims; each of their statements, as {@code auto_explain} logs them, uses an index and reads
     * about as many pages at 1,000,000 entries as at 10,000.
     */
    @Test
    void recordingAndCatchUpQueriesStayOnTheirIndexesAsTheOutboxGrows() throws Exception {
        Map<Integer, Map<String, Long>> pagesBySize = new TreeMap<>();
        for (int size : List.of(10_000, 1_000_000)) {
            reset();
            prefill(size, "PENDING");
            long now = System.currentTimeMillis();
            // 1,000 dead letters and 1% retrying later, spread over the outbox
            sql("UPDATE SWITCHYARD_DISPATCH SET STATE = 'DEAD_LETTER', DUE_AT = NULL, REASON = 'test' WHERE GROUP_ID IN (SELECT GROUP_ID FROM"
                    + " SWITCHYARD_OUTBOX WHERE OWNER_KEY IN (SELECT 'user:prefill-' || (i * " + size / 1_000 + ") FROM generate_series(1, 1000) i))");
            sql("UPDATE SWITCHYARD_DISPATCH SET DUE_AT = " + (now + 3_600_000) + ", REASON = 'test' WHERE STATE = 'PENDING' AND GROUP_ID IN (SELECT"
                    + " GROUP_ID FROM SWITCHYARD_OUTBOX WHERE OWNER_KEY IN (SELECT 'user:prefill-' || (i * 100 + 1) FROM generate_series(0, "
                    + (size / 100 - 1) + ") i))");
            sql("VACUUM ANALYZE");
            Map<String, Long> pages = new LinkedHashMap<>();
            pages.put("size", (long) size);
            String owner = "user:prefill-" + (size / 2 + 7);
            List<Replaceable> found = explained(pages, "replaceable", em -> DispatchStore.replaceable(em, SOURCE, EPOCH, "realm",
                    List.of(owner, "session:absent"), CrossingRefusals.UPDATES));
            assertEquals(1, found.size(), "the update finds the earlier obligation of its owner");
            List<String> due = explained(pages, "due", em -> DispatchStore.due(em, SOURCE, EPOCH, 0, now, PAGE));
            assertEquals(PAGE, due.size());
            ClaimResult claimed = explained(pages, "claim", em -> DispatchStore.claim(em, due.getFirst(), SOURCE, EPOCH, now, now + FENCE_MILLIS,
                    CaptureRoute.DIRECT, null, CLAIM_LIMIT));
            assertNotNull(claimed.claim(), "the due candidate is claimed");
            pages.remove("size");
            pagesBySize.put(size, pages);
        }
        Map<String, Long> small = pagesBySize.get(10_000);
        Map<String, Long> large = pagesBySize.get(1_000_000);
        LOG.info("EVIDENCE index use pages read at 10,000 entries {}, at 1,000,000 entries {}", small, large);
        assertTrue(SCANS.isEmpty(), SCANS::toString);
        // a hundred times the entries adds about one B-tree level to each lookup, not a hundred times the pages
        small.forEach((query, pages) -> assertTrue(large.get(query) <= 2 * pages + 16, query + " grows with the outbox: " + small + " " + large));
    }

    // runs work in one transaction whose statements auto_explain logs, asserts none scans an extension table, and adds its pages under name
    private static <T> T explained(Map<String, Long> pages, String name, Function<EntityManager, T> work) {
        int start = database.getLogs().length();
        T result = inTransaction(nodeA, em -> {
            em.unwrap(Session.class).doWork(connection -> {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("LOAD 'auto_explain'");
                    statement.execute("SET LOCAL auto_explain.log_min_duration = 0");
                    statement.execute("SET LOCAL auto_explain.log_analyze = on");
                    statement.execute("SET LOCAL auto_explain.log_buffers = on");
                }
            });
            return work.apply(em);
        });
        String plans = awaitPlans(start);
        assertFalse(plans.isEmpty(), name + " logs its plans");
        Matcher scan = Pattern.compile("Seq Scan on (switchyard_\\w+)").matcher(plans);
        while (scan.find()) {
            SCANS.add(name + " scans " + scan.group(1) + " at " + pages.getOrDefault("size", 0L) + " entries");
            LOG.info("PLAN {}:\n{}", name, plans);
        }
        long read = 0;
        Matcher buffers = Pattern.compile("(?m)^\\s*Query Text:.*$|Buffers: shared hit=(\\d+)(?: read=(\\d+))?").matcher(plans);
        boolean top = false;
        while (buffers.find()) {
            if (buffers.group(1) == null) {
                top = true;
            } else if (top) {
                // the first Buffers line of each plan is its root node, which includes the pages of its children
                read += Long.parseLong(buffers.group(1)) + (buffers.group(2) == null ? 0 : Long.parseLong(buffers.group(2)));
                top = false;
            }
        }
        pages.put(name, read);
        return result;
    }

    // the server writes the plans after the commit, so wait until no new lines arrive
    private static String awaitPlans(int start) {
        String logs = database.getLogs();
        for (int i = 0; i < 20; i++) {
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            String later = database.getLogs();
            if (later.length() == logs.length() && logs.length() > start) {
                break;
            }
            logs = later;
        }
        return logs.substring(Math.min(start, logs.length())).lines().filter(line -> !line.contains("LOAD") && !line.contains("SET LOCAL"))
                .reduce("", (a, b) -> a + b + "\n");
    }

    private record Load(long writes, long commitP50Micros, long commitP99Micros, long poolP99Micros, double writesPerSecond, long walBytesPerWrite,
            long bufferContentSamples, long lockSamples, long samples, long delivered, long backlogAtEnd, long firstDeliveryMillis,
            long drainMillis) {

        @Override
        public String toString() {
            return "writes=" + writes + " commitP50=" + commitP50Micros + "us commitP99=" + commitP99Micros + "us poolWaitP99=" + poolP99Micros
                    + "us throughput=" + Math.round(writesPerSecond) + "/s wal=" + walBytesPerWrite + "B/write bufferContentWaits="
                    + bufferContentSamples + "/" + samples + " lockWaits=" + lockSamples + "/" + samples + " delivered=" + delivered + " backlogAtEnd="
                    + backlogAtEnd + (firstDeliveryMillis < 0 ? "" : " firstDelivery=" + firstDeliveryMillis + "ms emptyAfterWrites=" + drainMillis
                            + "ms");
        }
    }

    // writers on both nodes record a user and a session per transaction, as a login does, as fast as they can or paced for 10 seconds; with
    // slots on both nodes that claim, send and retire, optionally until the outbox is empty
    private static Load write(int slotsPerNode, int ratePerSecond, boolean drain) throws Exception {
        sql("CHECKPOINT");
        int writers = 2 * WRITERS_PER_NODE;
        int perWriter = ratePerSecond > 0 ? ratePerSecond * 10 / writers : WRITES_PER_WRITER;
        long intervalNanos = ratePerSecond > 0 ? TimeUnit.SECONDS.toNanos(1) * writers / ratePerSecond : 0;
        long[] commits = new long[writers * perWriter];
        long[] pool = new long[writers * perWriter];
        AtomicLong firstDelivery = new AtomicLong(-1);
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicLong bufferContent = new AtomicLong();
        AtomicLong locks = new AtomicLong();
        AtomicLong samples = new AtomicLong();
        AtomicLong delivered = new AtomicLong();
        ExecutorService threads = Executors.newCachedThreadPool();
        List<Future<?>> background = new ArrayList<>();
        background.add(threads.submit(() -> {
            try (Connection connection = jdbc(); Statement statement = connection.createStatement()) {
                while (running.get()) {
                    try (ResultSet rows = statement.executeQuery("SELECT count(*) FILTER (WHERE wait_event = 'BufferContent'),"
                            + " count(*) FILTER (WHERE wait_event_type = 'Lock') FROM pg_stat_activity WHERE datname = '" + DATABASE + "'")) {
                        rows.next();
                        bufferContent.addAndGet(rows.getLong(1));
                        locks.addAndGet(rows.getLong(2));
                        samples.incrementAndGet();
                    }
                    Thread.sleep(5);
                }
            }
            return null;
        }));
        long started = System.nanoTime();
        if (slotsPerNode > 0) {
            for (int n = 0; n < 2; n++) {
                SessionFactory node = n == 0 ? nodeA : nodeB;
                for (int s = 0; s < slotsPerNode; s++) {
                    int start = Math.floorMod((n * slotsPerNode + s) * Buckets.COUNT / (2 * slotsPerNode), Buckets.COUNT);
                    background.add(threads.submit(() -> deliver(node, start, running, delivered, started, firstDelivery)));
                }
            }
        }
        long wal = walPosition();
        List<Future<?>> writing = new ArrayList<>();
        for (int w = 0; w < writers; w++) {
            int offset = w * perWriter;
            SessionFactory node = w % 2 == 0 ? nodeA : nodeB;
            long first = started + intervalNanos * w / writers;
            writing.add(threads.submit(() -> {
                for (int i = 0; i < perWriter; i++) {
                    long wait = first + intervalNanos * i - System.nanoTime();
                    if (wait > 0) {
                        TimeUnit.NANOSECONDS.sleep(wait);
                    }
                    String user = "user:" + UUID.randomUUID();
                    long begin = System.nanoTime();
                    try (EntityManager em = node.createEntityManager()) {
                        em.getTransaction().begin();
                        pool[offset + i] = System.nanoTime() - begin;
                        long now = System.currentTimeMillis();
                        DispatchStore.record(em, SOURCE, EPOCH, UUID.randomUUID().toString(),
                                List.of(obligation(user, null), obligation("session:" + UUID.randomUUID(), user)), now, now);
                        em.getTransaction().commit();
                    }
                    commits[offset + i] = System.nanoTime() - begin;
                }
                return null;
            }));
        }
        for (Future<?> writer : writing) {
            writer.get();
        }
        double seconds = (System.nanoTime() - started) / 1e9;
        long walBytes = walPosition() - wal;
        long written = System.nanoTime();
        long drainMillis = -1;
        if (drain) {
            while (rows("SWITCHYARD_DISPATCH") > 0 && millisSince(written) < 600_000) {
                Thread.sleep(50);
            }
            drainMillis = millisSince(written);
        }
        running.set(false);
        for (Future<?> task : background) {
            task.get();
        }
        threads.shutdown();
        Arrays.sort(commits);
        Arrays.sort(pool);
        return new Load(commits.length, commits[commits.length / 2] / 1_000, commits[commits.length * 99 / 100] / 1_000,
                pool[pool.length * 99 / 100] / 1_000, commits.length / seconds, walBytes / commits.length, bufferContent.get(), locks.get(),
                samples.get(), delivered.get(), rows("SWITCHYARD_DISPATCH"), firstDelivery.get(), drainMillis);
    }

    // one delivery slot as GroupDispatch runs it: scan from a rotating bucket, claim, mark in flight, send, retire
    private static Void deliver(SessionFactory node, int startBucket, AtomicBoolean running, AtomicLong delivered, long started, AtomicLong first)
            throws InterruptedException {
        int cursor = startBucket;
        while (running.get()) {
            long now = System.currentTimeMillis();
            int from = cursor;
            List<Candidate> page = inTransaction(node, em -> DispatchStore.candidates(em, SOURCE, EPOCH, from, now, 1));
            if (page.isEmpty()) {
                Thread.sleep(50);
                continue;
            }
            Candidate candidate = page.getFirst();
            cursor = Math.floorMod(candidate.bucket() + 1, Buckets.COUNT);
            ClaimResult claimed = inTransaction(node, em -> DispatchStore.claim(em, candidate.groupId(), SOURCE, EPOCH, now, now + FENCE_MILLIS,
                    CaptureRoute.DIRECT, null, CLAIM_LIMIT));
            if (claimed.claim() == null) {
                continue;
            }
            inTransaction(node, em -> DispatchStore.markInFlight(em, claimed.claim()));
            Thread.sleep(SEND_MILLIS);
            inTransaction(node, em -> DispatchStore.retired(em, claimed.claim().attemptId(), claimed.claim().groupIds(), System.currentTimeMillis()));
            delivered.addAndGet(claimed.claim().groupIds().size());
            first.compareAndSet(-1, millisSince(started));
        }
        return null;
    }

    // pages read by the due scan and the age probe of one bucket, and the time of the refresh summary
    private static String probes() throws Exception {
        try (Connection connection = jdbc(); Statement statement = connection.createStatement()) {
            String due = explain(statement, "SELECT GROUP_ID FROM SWITCHYARD_DISPATCH WHERE SOURCE_CLUSTER = 'BLUE' AND EPOCH = '" + EPOCH
                    + "' AND BUCKET = 0 AND DUE_AT <= " + System.currentTimeMillis() + " ORDER BY DUE_AT, GROUP_ID LIMIT " + PAGE);
            String oldest = explain(statement, "SELECT CREATED_AT FROM SWITCHYARD_OUTBOX WHERE SOURCE_CLUSTER = 'BLUE' AND EPOCH = '" + EPOCH
                    + "' AND BUCKET = 0 ORDER BY CREATED_AT LIMIT 1");
            long summarizing = System.nanoTime();
            summary();
            return "dueScanPages=" + pages(due) + (due.contains(DUE) ? " (index)" : " (no index)") + " ageProbePages=" + pages(oldest)
                    + (oldest.contains(OLDEST) ? " (index)" : " (no index)") + " summary=" + millisSince(summarizing) + "ms";
        }
    }

    private static long pages(String plan) {
        Matcher matcher = BUFFERS.matcher(plan);
        if (!matcher.find()) {
            return 0;
        }
        return Long.parseLong(matcher.group(1)) + (matcher.group(2) == null ? 0 : Long.parseLong(matcher.group(2)));
    }

    private static OutboxSummary summary() {
        return inTransaction(nodeA, em -> DispatchStore.summary(em, SOURCE, EPOCH, 100_000L));
    }

    private static void layout(int buckets, boolean due, boolean oldest) throws SQLException {
        sql("DROP TRIGGER IF EXISTS switchyard_outbox_buckets ON SWITCHYARD_OUTBOX");
        sql("DROP TRIGGER IF EXISTS switchyard_dispatch_buckets ON SWITCHYARD_DISPATCH");
        sql("CREATE TRIGGER switchyard_outbox_buckets BEFORE INSERT ON SWITCHYARD_OUTBOX FOR EACH ROW EXECUTE FUNCTION switchyard_buckets(" + buckets
                + ")");
        sql("CREATE TRIGGER switchyard_dispatch_buckets BEFORE INSERT ON SWITCHYARD_DISPATCH FOR EACH ROW EXECUTE FUNCTION switchyard_buckets("
                + buckets + ")");
        index(DUE, due);
        index(OLDEST, oldest);
    }

    private static void index(String name, boolean present) throws SQLException {
        sql("DROP INDEX IF EXISTS " + name);
        if (present) {
            sql(INDEXES.get(name));
        }
    }

    // a backlog written before the measurement, oldest first, with one owner per obligation
    private static void prefill(int count, String state) throws SQLException {
        long base = System.currentTimeMillis() - count - 60_000;
        sql("INSERT INTO SWITCHYARD_OUTBOX (OBLIGATION_ID, SOURCE_CLUSTER, EPOCH, REALM_ID, GROUP_ID, GROUP_POSITION, BUCKET, KIND, OWNER_KEY,"
                + " CREATED_AT) SELECT md5('o' || i)::uuid::text, 'BLUE', '" + EPOCH + "', 'realm', md5('g' || i)::uuid::text, 0, i % 64,"
                + " 'USER_UPSERT', 'user:prefill-' || i, " + base + " + i FROM generate_series(1, " + count + ") i");
        sql("INSERT INTO SWITCHYARD_OWNER (OWNER_KEY, OBLIGATION_ID) SELECT OWNER_KEY, OBLIGATION_ID FROM SWITCHYARD_OUTBOX");
        boolean queued = state.equals("QUEUED");
        sql("INSERT INTO SWITCHYARD_DISPATCH (GROUP_ID, SOURCE_CLUSTER, EPOCH, BUCKET, STATE, ATTEMPT_ID, INCARNATION, DUE_AT, VERSION)"
                + " SELECT GROUP_ID, SOURCE_CLUSTER, EPOCH, BUCKET, '" + state + "', " + (queued ? "GROUP_ID, '" + OLD_QUEUE + "', NULL" : "NULL, NULL,"
                + " CREATED_AT") + ", 0 FROM SWITCHYARD_OUTBOX");
        sql("VACUUM ANALYZE");
    }

    private static void assertOrphanFree() throws SQLException {
        assertEquals(0, rows("SWITCHYARD_OWNER o WHERE NOT EXISTS (SELECT 1 FROM SWITCHYARD_OUTBOX b WHERE b.OBLIGATION_ID = o.OBLIGATION_ID)"),
                "no owner relation without its obligation");
        assertEquals(0, rows("SWITCHYARD_OUTBOX b WHERE NOT EXISTS (SELECT 1 FROM SWITCHYARD_DISPATCH d WHERE d.GROUP_ID = b.GROUP_ID)"),
                "no obligation without its scheduling row");
        assertEquals(0, rows("SWITCHYARD_DISPATCH d WHERE NOT EXISTS (SELECT 1 FROM SWITCHYARD_OUTBOX b WHERE b.GROUP_ID = d.GROUP_ID)"),
                "no scheduling row without its obligations");
    }

    private static long walPosition() throws SQLException {
        try (Connection connection = jdbc(); Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery("SELECT pg_wal_lsn_diff(pg_current_wal_lsn(), '0/0')::bigint")) {
            result.next();
            return result.getLong(1);
        }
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

    private static void sql(String sql) throws SQLException {
        try (Connection connection = jdbc(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static long millisSince(long nanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - nanos);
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
                .setProperty("hibernate.connection.pool_size", String.valueOf(POOL));
        provider.getEntities().forEach(configuration::addAnnotatedClass);
        return configuration.buildSessionFactory();
    }

    private static Connection jdbc() throws SQLException {
        return DriverManager.getConnection(database.getJdbcUrl(), DATABASE, password);
    }
}
