// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.output.Slf4jLogConsumer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The clone boundary of 031 (T-407, A-102): how late a transaction that began before a node starts recording can still commit.
 * One node keeps Keycloak's default transaction timeout and reports it; the other runs with a short explicit timeout, so that real expiry
 * takes seconds rather than five minutes, and holds a write open in its body, in its before-completion callbacks, in a flush that waits for
 * a row lock and in a commit that the database delays. A connection of the test's own measures when, if ever, the write becomes visible.
 * Each case logs {@code EVIDENCE} lines for the plan.
 * <p>
 * Only the Maven profile {@code extended} runs it; {@code -Dkeycloak.blue.version} selects the version under test.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CloneBoundaryIT {

    private static final Logger LOG = LoggerFactory.getLogger(CloneBoundaryIT.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String REALM = SwitchyardEnvironment.REALM;
    private static final String DATABASE = "keycloak";
    /** The short explicit timeout of node2; the production wait is not shortened. */
    private static final int TIMEOUT_SECONDS = 10;
    /** How long each case holds its write beyond the timeout. */
    private static final long BEYOND_MILLIS = TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS + 8);

    private static final Network NETWORK = Network.newNetwork();
    private static final List<GenericContainer<?>> CONTAINERS = new ArrayList<>();
    private static String version;
    private static Secrets secrets;
    private static PostgreSQLContainer database;
    private static GenericContainer<?> writer;
    private static GenericContainer<?> observer;
    private static KeycloakNode node1;
    private static KeycloakNode node2;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(() -> CONTAINERS.stream()
            .filter(GenericContainer::isRunning)
            .map(container -> "=== " + container.getNetworkAliases() + "\n" + container.getLogs())
            .collect(Collectors.joining("\n")));

    @BeforeAll
    static void start() {
        E2eSettings settings = E2eSettings.load();
        version = settings.blueVersion();
        secrets = Secrets.generate();
        database = new PostgreSQLContainer(DockerImageName.parse(settings.postgresImage()).asCompatibleSubstituteFor("postgres"))
                .withDatabaseName(DATABASE)
                .withUsername(DATABASE)
                .withPassword(secrets.databasePassword())
                .withNetwork(NETWORK)
                .withNetworkAliases("db");
        CONTAINERS.add(database);
        database.start();
        String base = settings.keycloakImage(version);
        ImageFromDockerfile image = SwitchyardEnvironment.imageBuild("switchyard-probe-e2e-" + E2eSettings.imageTag(version))
                .withFileFromPath("switchyard-e2e-providers.jar", settings.e2eProvidersJar())
                .withFileFromPath("switchyard-spi.jar", settings.spiJar())
                .withDockerfileFromBuilder(builder -> builder.from(base)
                        .copy("switchyard-e2e-providers.jar", "/opt/keycloak/providers/")
                        .copy("switchyard-spi.jar", "/opt/keycloak/providers/")
                        // Keycloak decides at build time whether the probe's providers are supported; each node names itself at runtime
                        .env("PROBE_NODE", "build")
                        .run("/opt/keycloak/bin/kc.sh build --db=postgres --health-enabled=true"));
        writer = keycloak(image, "node1", Map.of());
        node1 = new KeycloakNode("node1", writer, secrets.adminClientSecret());
        observer = keycloak(image, "node2", Map.of("KC_TRANSACTION_DEFAULT_TIMEOUT", TIMEOUT_SECONDS + "s"));
        node2 = new KeycloakNode("node2", observer, secrets.adminClientSecret());
        node1.admin().post("", Map.of(
                "realm", REALM,
                "enabled", true));
        LOG.info("EVIDENCE version={}", version);
    }

    private static GenericContainer<?> keycloak(ImageFromDockerfile image, String name, Map<String, String> env) {
        GenericContainer<?> container = new GenericContainer<>(image)
                .withNetwork(NETWORK)
                .withNetworkAliases(name)
                .withEnv("KC_BOOTSTRAP_ADMIN_USERNAME", "admin")
                .withEnv("KC_BOOTSTRAP_ADMIN_PASSWORD", secrets.adminPassword())
                .withEnv("KC_BOOTSTRAP_ADMIN_CLIENT_ID", AdminClient.CLIENT_ID)
                .withEnv("KC_BOOTSTRAP_ADMIN_CLIENT_SECRET", secrets.adminClientSecret())
                .withEnv("KC_DB_URL", "jdbc:postgresql://db:5432/" + DATABASE)
                .withEnv("KC_DB_USERNAME", DATABASE)
                .withEnv("KC_DB_PASSWORD", secrets.databasePassword())
                .withEnv("KC_HTTP_ENABLED", "true")
                .withEnv("KC_HOSTNAME_STRICT", "false")
                .withEnv("KC_SHUTDOWN_DELAY", "0")
                .withEnv("PROBE_NODE", name)
                // a GREEN target whose controller and peer do not answer; capture stays asleep, so the extension only applies
                .withEnv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__CLUSTER", "GREEN")
                .withEnv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__CONTROLLER_URL", "http://controller.invalid:9000")
                .withEnv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__PEER_URL", "http://peer.invalid:8080")
                .withEnv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__SECRET", secrets.switchyardSecret())
                .withEnv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__ENCRYPTION_KEY", secrets.encryptionKey())
                .withEnv(env)
                .withCommand("start", "--optimized")
                .withExposedPorts(8080, 9000)
                .withLogConsumer(new Slf4jLogConsumer(LoggerFactory.getLogger("keycloak-" + name)))
                .waitingFor(Wait.forHttp("/health/ready").forPort(9000).withStartupTimeout(Duration.ofMinutes(5)));
        CONTAINERS.add(container);
        container.start();
        return container;
    }

    @AfterAll
    static void stop() {
        for (int i = CONTAINERS.size() - 1; i >= 0; i--) {
            CONTAINERS.get(i).stop();
        }
        NETWORK.close();
    }

    @AfterEach
    void disarm() {
        for (KeycloakNode node : List.of(node1, node2)) {
            probe(node, "DELETE", "arms", null);
        }
    }

    @Test
    @Order(1)
    void theUnmodifiedServerReportsTheDefaultTimeoutApartFromTheSetupTimeout() throws Exception {
        JsonNode defaults = timeouts(node1);
        LOG.info("EVIDENCE timeouts default node: {}", defaults);
        assertEquals(300, defaults.get("narayanaDefaultSeconds").asInt());
        assertEquals("5m", defaults.get("kc.transaction-default-timeout").asText());
        assertEquals("30m", defaults.get("kc.transaction-setup-timeout").asText());
        long remaining = defaults.get("remainingMillis").asLong();
        assertTrue(remaining > 290_000 && remaining <= 300_000, "a request transaction runs with the default: " + remaining);

        JsonNode explicit = timeouts(node2);
        LOG.info("EVIDENCE timeouts explicit node: {}", explicit);
        assertEquals(TIMEOUT_SECONDS, explicit.get("narayanaDefaultSeconds").asInt());
        assertTrue(explicit.get("remainingMillis").asLong() <= TIMEOUT_SECONDS * 1000L);
    }

    @Test
    @Order(2)
    void aWriteHeldInItsBodyBeyondTheTimeoutNeverCommits() throws Exception {
        String user = createUser("body");
        long start = System.nanoTime();
        HttpResponse<String> response = write(node2, user, Map.of("attribute", "late", "sleepMillis", BEYOND_MILLIS));
        LOG.info("EVIDENCE body: status {} after {} ms: {}", response.statusCode(), elapsed(start), response.body());
        assertNotEquals(200, response.statusCode());
        assertNull(attribute(user, "probe"));
    }

    @Test
    @Order(3)
    void aWritePausedInBeforeCompletionBeyondTheTimeout() throws Exception {
        String user = createUser("before-completion");
        String arm = arm(node2, "PAUSE", "UserAttributeEntity", user, "INSERT");
        long start = System.nanoTime();
        CompletableFuture<HttpResponse<String>> pending = CompletableFuture.supplyAsync(() -> write(node2, user, Map.of("attribute", "late")));
        assertTrue(reached(node2, arm, 30_000));
        Thread.sleep(BEYOND_MILLIS);
        probe(node2, "POST", "arms/" + arm + "/release", null);
        HttpResponse<String> response = pending.get(2, TimeUnit.MINUTES);
        long visible = visibleWithin(user, "probe", 5_000);
        LOG.info("EVIDENCE before-completion: status {} after {} ms, visible {}", response.statusCode(), elapsed(start), visible);
        assertNotEquals(200, response.statusCode());
        assertEquals(-1, visible);
    }

    @Test
    @Order(4)
    void aFlushWaitingForARowLockBeyondTheTimeout() throws Exception {
        String user = createUser("lock-wait");
        assertEquals(200, write(node2, user, Map.of("attribute", "before")).statusCode());
        HttpResponse<String> response;
        long start;
        try (Connection lock = jdbc()) {
            lock.setAutoCommit(false);
            try (PreparedStatement select = lock.prepareStatement("SELECT 1 FROM user_attribute WHERE user_id = ? AND name = 'probe' FOR UPDATE")) {
                select.setString(1, user);
                select.executeQuery().close();
            }
            start = System.nanoTime();
            CompletableFuture<HttpResponse<String>> pending = CompletableFuture.supplyAsync(() -> write(node2, user, Map.of("attribute", "late")));
            Thread.sleep(BEYOND_MILLIS);
            LOG.info("EVIDENCE lock-wait: lock released after {} ms, request done {}", elapsed(start), pending.isDone());
            lock.commit();
            response = pending.get(2, TimeUnit.MINUTES);
        }
        Thread.sleep(2_000);
        String value = attribute(user, "probe");
        LOG.info("EVIDENCE lock-wait: status {} after {} ms, value {}", response.statusCode(), elapsed(start), value);
        assertNotEquals(200, response.statusCode());
        assertEquals("before", value);
    }

    @Test
    @Order(5)
    void aCommitThatTheDatabaseDelaysBeyondTheTimeout() throws Exception {
        String user = createUser("slow-commit");
        try (Connection connection = jdbc(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE OR REPLACE FUNCTION probe_slow_commit() RETURNS trigger AS $$ BEGIN"
                    + " PERFORM pg_sleep(" + BEYOND_MILLIS / 1000 + "); RETURN NULL; END $$ LANGUAGE plpgsql");
            statement.execute("DROP TRIGGER IF EXISTS probe_slow_commit ON user_attribute");
            statement.execute("CREATE CONSTRAINT TRIGGER probe_slow_commit AFTER INSERT ON user_attribute DEFERRABLE INITIALLY DEFERRED"
                    + " FOR EACH ROW WHEN (NEW.name = 'probe-slow') EXECUTE FUNCTION probe_slow_commit()");
        }
        try {
            long start = System.nanoTime();
            CompletableFuture<HttpResponse<String>> pending = CompletableFuture.supplyAsync(() -> write(node2, user, Map.of("slowAttribute", "late")));
            // sample the barrier once the node has given up on the transaction, as R-CAP-26 does after the last confirmation;
            // a snapshot's xmax is one past the latest completed ID and can lie below a running one, so take a new ID instead
            Thread.sleep(Math.max(0, TIMEOUT_SECONDS * 1000L + 1_500 - elapsed(start)));
            long sampledAfter = elapsed(start);
            long horizon;
            long oldestAgeMillis;
            try (Connection connection = jdbc(); Statement statement = connection.createStatement()) {
                try (ResultSet result = statement.executeQuery("SELECT pg_current_xact_id()::text::bigint")) {
                    result.next();
                    horizon = result.getLong(1);
                }
                try (ResultSet result = statement.executeQuery("SELECT coalesce((extract(epoch FROM now() - min(xact_start)) * 1000)::bigint, -1)"
                        + " FROM pg_stat_activity WHERE backend_xid IS NOT NULL AND pid <> pg_backend_pid()")) {
                    result.next();
                    oldestAgeMillis = result.getLong(1);
                }
            }
            long visible = -1;
            long open = -1;
            boolean openedBeforeVisible = false;
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(BEYOND_MILLIS + 15_000);
            while (System.nanoTime() < deadline && (visible < 0 || open < 0)) {
                // the barrier first: a commit between the two queries would otherwise look like a barrier that opened too early
                if (open < 0 && barrierOpen(horizon)) {
                    open = elapsed(start);
                    openedBeforeVisible = attribute(user, "probe-slow") == null;
                }
                if (visible < 0 && attribute(user, "probe-slow") != null) {
                    visible = elapsed(start);
                }
                Thread.sleep(100);
            }
            HttpResponse<String> response = pending.get(2, TimeUnit.MINUTES);
            LOG.info("EVIDENCE slow-commit: status {} after {} ms, visible after {} ms (timeout {} s)", response.statusCode(), elapsed(start),
                    visible, TIMEOUT_SECONDS);
            LOG.info("EVIDENCE snapshot-barrier: sampled after {} ms with the oldest writing transaction {} ms old, open after {} ms", sampledAfter,
                    oldestAgeMillis, open);
            // characterizes: once the commit has started, the database finishes it whatever the client's timeout
            assertTrue(visible > TIMEOUT_SECONDS * 1000L, "the delayed commit became visible after the timeout: " + visible);
            // R-CAP-26, A-102: the barrier sampled after the node gave up stays closed until the commit is visible, then opens
            assertTrue(oldestAgeMillis >= sampledAfter - 1_000, "the delayed commit holds a transaction ID: " + oldestAgeMillis);
            assertTrue(open >= 0 && !openedBeforeVisible, "the barrier opened at " + open + " ms, before the commit became visible");
            assertTrue(open - visible < 5_000, "the barrier opened soon after the commit: " + open);
        } finally {
            try (Connection connection = jdbc(); Statement statement = connection.createStatement()) {
                statement.execute("DROP TRIGGER IF EXISTS probe_slow_commit ON user_attribute");
            }
        }
    }

    private static JsonNode timeouts(KeycloakNode node) throws Exception {
        HttpResponse<String> response = probe(node, "GET", "timeouts", null);
        assertEquals(200, response.statusCode(), response.body());
        return MAPPER.readTree(response.body());
    }

    /** The {@link System#nanoTime()} when the attribute first became visible, or -1 if it did not within the time. */
    private static long visibleWithin(String user, String name, long millis) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        while (System.nanoTime() < deadline) {
            if (attribute(user, name) != null) {
                return System.nanoTime();
            }
            Thread.sleep(100);
        }
        return -1;
    }

    private static boolean barrierOpen(long horizon) throws SQLException {
        try (Connection connection = jdbc();
                Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery("SELECT pg_snapshot_xmin(pg_current_snapshot())::text::bigint")) {
            result.next();
            return result.getLong(1) > horizon;
        }
    }

    private static long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private static String attribute(String user, String name) throws SQLException {
        try (Connection connection = jdbc();
                PreparedStatement select = connection.prepareStatement("SELECT value FROM user_attribute WHERE user_id = ? AND name = ?")) {
            select.setString(1, user);
            select.setString(2, name);
            try (ResultSet result = select.executeQuery()) {
                return result.next() ? result.getString(1) : null;
            }
        }
    }

    private static Connection jdbc() throws SQLException {
        return DriverManager.getConnection(database.getJdbcUrl(), DATABASE, secrets.databasePassword());
    }

    private String createUser(String username) {
        return node1.admin().create("/" + REALM + "/users", Map.of("username", username, "enabled", true));
    }

    private static HttpResponse<String> probe(KeycloakNode node, String method, String path, String json) {
        return node.admin().send(method, "/" + REALM + "/switchyard-probe/" + path, json == null ? "" : json);
    }

    private static HttpResponse<String> write(KeycloakNode node, String user, Map<String, Object> body) {
        try {
            return probe(node, "POST", "users/" + user + "/write", MAPPER.writeValueAsString(body));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String arm(KeycloakNode node, String action, String entity, String entityId, String op) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("action", action);
        body.put("entity", entity);
        body.put("entityId", entityId);
        body.put("op", op);
        HttpResponse<String> response = probe(node, "POST", "arms", MAPPER.writeValueAsString(body));
        assertEquals(200, response.statusCode(), response.body());
        return MAPPER.readTree(response.body()).get("id").asText();
    }

    private static boolean reached(KeycloakNode node, String arm, long timeoutMillis) throws Exception {
        HttpResponse<String> response = probe(node, "GET", "arms/" + arm + "/reached?timeoutMillis=" + timeoutMillis, null);
        assertEquals(200, response.statusCode(), response.body());
        return MAPPER.readTree(response.body()).get("reached").asBoolean();
    }
}
