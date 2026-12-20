// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e.providers.probe;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import org.hibernate.engine.spi.SharedSessionContractImplementor;
import org.jboss.logging.Logger;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.utils.KeycloakSessionUtil;

/**
 * The transaction probe of 031 (T-405): each traced write adds a marker row through the writer's own connection just before its
 * transaction completes, so the marker commits or rolls back exactly with the write. Armed faults fail or pause that transaction
 * after its markers are written. Test-only; never part of the extension.
 */
public final class Probe {

    /** The session attribute that marks an inbound mirror write in the writer's own session. */
    public static final String MIRROR = "switchyard.probe.mirror";

    /** The attribute with which the Switchyard extension marks the session of an apply, {@code Switchyard.MIRROR_INBOUND_APPLY}. */
    static final String APPLY = "MIRROR_INBOUND_APPLY";

    private static final String RECEIPT = "switchyard.probe.receipt";

    private static final Logger LOG = Logger.getLogger(Probe.class);
    private static final String NODE = System.getenv("PROBE_NODE");

    /** Only {@code WriterBoundaryIT} names its nodes; the other tests share the JAR and keep Keycloak's providers unwrapped. */
    static final boolean ACTIVE = NODE != null;
    private static final Map<String, Arm> ARMS = new ConcurrentHashMap<>();
    private static final AtomicInteger ARM_IDS = new AtomicInteger();

    static final List<String> DDL = List.of(
            "SELECT pg_advisory_xact_lock(4711)",
            "CREATE TABLE IF NOT EXISTS PROBE_MARKER (ID BIGSERIAL PRIMARY KEY, ENTITY VARCHAR(255) NOT NULL, ENTITY_ID VARCHAR(1024),"
                    + " OWNER VARCHAR(255), OP VARCHAR(64) NOT NULL, PATH VARCHAR(1024) NOT NULL, THREAD VARCHAR(255) NOT NULL, NODE VARCHAR(64) NOT NULL,"
                    + " KS VARCHAR(32), SUPPRESSED BOOLEAN NOT NULL, EPOCH BIGINT, TX BIGINT NOT NULL, CREATED TIMESTAMP NOT NULL DEFAULT clock_timestamp())",
            "CREATE TABLE IF NOT EXISTS PROBE_STATE (ID INT PRIMARY KEY, EPOCH BIGINT NOT NULL)",
            "INSERT INTO PROBE_STATE (ID, EPOCH) VALUES (1, 0) ON CONFLICT DO NOTHING");

    private static final String INSERT = "INSERT INTO PROBE_MARKER (ENTITY, ENTITY_ID, OWNER, OP, PATH, THREAD, NODE, KS, SUPPRESSED, EPOCH, TX)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, (SELECT EPOCH FROM PROBE_STATE WHERE ID = 1), txid_current())";

    private Probe() {
    }

    /** What a traced write was, and where and for whom it ran, taken when the write happened, not when its transaction completes. */
    record Marker(String entity, String entityId, String owner, String op, String path, String thread, String ks, boolean suppressed) {
    }

    /** An armed fault: {@code FAIL} throws, {@code PAUSE} blocks until released, both after the transaction's markers are written. */
    record Arm(String id, String action, String entity, String entityId, String op, String path, AtomicInteger remaining,
            CountDownLatch reached, CountDownLatch released) {

        boolean matches(Marker marker) {
            return (entity == null || entity.equals(marker.entity()))
                    && (entityId == null || (marker.entityId() != null && marker.entityId().contains(entityId))
                            || (marker.owner() != null && marker.owner().equals(entityId)))
                    && (op == null || op.equals(marker.op()))
                    && (path == null || marker.path().contains(path));
        }
    }

    static Marker marker(String entity, String entityId, String owner, String op) {
        KeycloakSession session = KeycloakSessionUtil.getKeycloakSession();
        boolean suppressed = mirrored(session);
        return new Marker(entity, entityId, owner, op, path(), Thread.currentThread().getName(),
                session == null ? null : Integer.toHexString(System.identityHashCode(session)), suppressed);
    }

    static boolean mirrored(KeycloakSession session) {
        return session != null && (session.getAttribute(MIRROR) != null || session.getAttribute(APPLY) != null);
    }

    /**
     * Records the test receipt of an apply once, in the transaction of the session that applies, as the extension would store its receipt (T-406).
     * The first provider call of the apply writes it, so a batch whose changes all commit elsewhere still has it in the apply's transaction.
     */
    static void receipt(KeycloakSession session) {
        if (!mirrored(session) || session.getAttribute(RECEIPT) != null) {
            return;
        }
        session.setAttribute(RECEIPT, Boolean.TRUE);
        SharedSessionContractImplementor source = session.getProvider(JpaConnectionProvider.class).getEntityManager()
                .unwrap(SharedSessionContractImplementor.class);
        record(source, marker("RECEIPT", null, null, "INSERT"));
    }

    /**
     * Adds the marker to the Hibernate session's transaction: Hibernate flushes and then runs the callbacks before the transaction completes,
     * on the writer's enlisted connection, without a new transaction and without another flush.
     */
    static void record(SharedSessionContractImplementor source, Marker marker) {
        source.getTransactionCompletionCallbacks().registerCallback((SharedSessionContractImplementor s) -> write(s, marker));
    }

    private static void write(SharedSessionContractImplementor s, Marker marker) {
        s.doWork(connection -> {
            try (PreparedStatement insert = connection.prepareStatement(INSERT)) {
                insert.setString(1, marker.entity());
                insert.setString(2, marker.entityId());
                insert.setString(3, marker.owner());
                insert.setString(4, marker.op());
                insert.setString(5, marker.path());
                insert.setString(6, marker.thread());
                insert.setString(7, NODE);
                insert.setString(8, marker.ks());
                insert.setBoolean(9, marker.suppressed());
                insert.executeUpdate();
            }
        });
        for (Arm arm : ARMS.values()) {
            if (arm.matches(marker) && arm.remaining().getAndUpdate(n -> n > 0 ? n - 1 : n) > 0) {
                LOG.infof("Probe %s %s at %s", arm.action(), arm.id(), marker);
                arm.reached().countDown();
                if ("PAUSE".equals(arm.action())) {
                    try {
                        if (!arm.released().await(10, TimeUnit.MINUTES)) {
                            throw new IllegalStateException("probe pause " + arm.id() + " was never released");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                } else {
                    throw new IllegalStateException("probe failure " + arm.id() + " at " + marker.entity() + " " + marker.op());
                }
            }
        }
    }

    static String arm(String action, String entity, String entityId, String op, String path, int times) {
        if (!Set.of("FAIL", "PAUSE").contains(action)) {
            throw new IllegalArgumentException("action must be FAIL or PAUSE");
        }
        String id = NODE + "-" + ARM_IDS.incrementAndGet();
        ARMS.put(id, new Arm(id, action, entity, entityId, op, path, new AtomicInteger(times), new CountDownLatch(1), new CountDownLatch(1)));
        return id;
    }

    static boolean reached(String id, long timeoutMillis) throws InterruptedException {
        Arm arm = ARMS.get(id);
        return arm != null && arm.reached().await(timeoutMillis, TimeUnit.MILLISECONDS);
    }

    static void release(String id) {
        Arm arm = ARMS.get(id);
        if (arm != null) {
            arm.released().countDown();
        }
    }

    static void disarm() {
        ARMS.values().forEach(arm -> arm.released().countDown());
        ARMS.clear();
    }

    static void createSchema(java.sql.Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            for (String sql : DDL) {
                statement.execute(sql);
            }
        }
    }

    /** The Keycloak frames that show which transaction ran the write, innermost first. */
    private static String path() {
        List<String> frames = StackWalker.getInstance().walk(stream -> stream
                .map(frame -> label(frame.getClassName(), frame.getMethodName()))
                .filter(label -> label != null)
                .collect(Collectors.toList()));
        StringBuilder path = new StringBuilder();
        String last = null;
        for (String frame : frames) {
            if (!frame.equals(last)) {
                path.append(path.isEmpty() ? "" : ">").append(frame);
                last = frame;
            }
        }
        return path.isEmpty() ? "request" : path.toString();
    }

    private static String label(String className, String method) {
        String simple = className.substring(className.lastIndexOf('.') + 1);
        int inner = simple.indexOf('$');
        String outer = inner < 0 ? simple : simple.substring(0, inner);
        return switch (outer) {
            case "PersistentSessionsWorker" -> "worker";
            case "DefaultInfinispanTransactionProvider" -> switch (method) {
                case "prepareStep" -> "prepare";
                case "commitDatabaseUpdates" -> "deferred";
                default -> null;
            };
            case "KeycloakModelUtils" -> method.startsWith("runJobInTransaction") ? "job"
                    : method.startsWith("enlistAfter") || method.contains("lambda$enlistAfter") ? "after-completion" : null;
            case "EventBuilder" -> "send".equals(method) ? "event" : null;
            case "ProbeResource" -> "probe";
            case "DefaultKeycloakTransactionManager" -> "commit".equals(method) ? "commit" : "rollback".equals(method) ? "rollback" : null;
            default -> null;
        };
    }
}
