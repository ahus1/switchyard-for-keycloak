// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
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
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.output.Slf4jLogConsumer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The source commit boundary of 031 (T-405, A-99): two Keycloak nodes of one version share a database, and the test-only probe in
 * {@code switchyard-e2e-providers} adds a marker row through each writer's own Hibernate session just before its transaction completes.
 * A connection of the test's own then shows that each marker commits exactly with the rows of its writer, in the same database transaction,
 * and never without them, on the ordinary, nested, deferred and worker paths, after rollbacks, injected failures and a killed node.
 * Each case logs the paths it saw as {@code EVIDENCE} lines for the plan.
 * <p>
 * Only the Maven profile {@code extended} runs it; {@code -Dkeycloak.blue.version} selects the version under test.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class WriterBoundaryIT {

    private static final Logger LOG = LoggerFactory.getLogger(WriterBoundaryIT.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String REALM = "probe";
    private static final String CLIENT = "probe-client";
    private static final String DATABASE = "keycloak";
    /** Longer than the 5 s dispatch grace, so a pause shows what a competing relay would see after it. */
    private static final Duration BEYOND_GRACE = Duration.ofSeconds(6);
    private static final long LOW_32_BITS = 0xFFFFFFFFL;

    private static final Network NETWORK = Network.newNetwork();
    private static final List<GenericContainer<?>> CONTAINERS = new ArrayList<>();
    private static String version;
    private static Secrets secrets;
    private static PostgreSQLContainer database;
    private static GenericContainer<?> writer;
    private static GenericContainer<?> observer;
    private static KeycloakNode node1;
    private static KeycloakNode node2;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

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
                .withDockerfileFromBuilder(builder -> builder.from(base)
                        .copy("switchyard-e2e-providers.jar", "/opt/keycloak/providers/")
                        // Keycloak decides at build time whether the probe's providers are supported; each node names itself at runtime
                        .env("PROBE_NODE", "build")
                        .run("/opt/keycloak/bin/kc.sh build --db=postgres --health-enabled=true"));
        writer = keycloak(image, "node1", Map.of());
        node1 = new KeycloakNode("node1", writer, secrets.adminClientSecret());
        // 26.6 hands batched session writes to PersistentSessionsWorker only with this option; later minors removed the worker
        observer = keycloak(image, "node2", version.startsWith("26.6.") ? Map.of("KC_SPI_USER_SESSIONS__INFINISPAN__USE_BATCHES", "true") : Map.of());
        node2 = new KeycloakNode("node2", observer, secrets.adminClientSecret());
        node1.admin().post("", Map.of(
                "realm", REALM,
                "enabled", true,
                "eventsEnabled", true,
                "enabledEventTypes", List.of("LOGIN", "LOGOUT", "REFRESH_TOKEN", "REFRESH_TOKEN_ERROR", "UPDATE_PROFILE", "UPDATE_PROFILE_ERROR"),
                "revokeRefreshToken", true,
                "refreshTokenMaxReuse", 0));
        node1.admin().post("/" + REALM + "/clients", Map.of(
                "clientId", CLIENT,
                "publicClient", true,
                "directAccessGrantsEnabled", true,
                "standardFlowEnabled", false));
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
            if (running(node)) {
                probe(node, "DELETE", "arms", "{}");
            }
        }
    }

    @Test
    @Order(1)
    void userWritesCommitWithTheirMarkersAndRollBackWithThem() throws Exception {
        String user = createUser("user-writes");
        assertEquals(200, write(node1, user, Map.of("attribute", "a")).statusCode());
        long tx = xmin("SELECT xmin FROM user_attribute WHERE user_id = ? AND name = 'probe'", user);
        assertMarker(user, "UserModel", "setSingleAttribute", tx);
        assertMarker(user, "UserAttributeEntity", "INSERT", tx);

        int before = markers(user).size();
        assertEquals(400, write(node1, user, Map.of("attribute", "b", "fail", true)).statusCode());
        assertEquals("a", value("SELECT value FROM user_attribute WHERE user_id = ? AND name = 'probe'", user));
        assertEquals(before, markers(user).size(), "a rolled back write left no marker");

        // UserAdapter removes attributes with a bulk delete that no row event sees; the model's wrapper records it in the same transaction
        assertEquals(200, write(node1, user, Map.of("removeAttribute", true, "federatedSet", "witness")).statusCode());
        assertNull(value("SELECT value FROM user_attribute WHERE user_id = ? AND name = 'probe'", user));
        assertMarker(user, "UserModel", "removeAttribute", xmin("SELECT xmin FROM fed_user_attribute WHERE user_id = ? AND name = 'probe'", user));
        evidence("user", user);
    }

    @Test
    @Order(2)
    void federatedBulkRemovalCommitsWithItsMarker() throws Exception {
        String user = createUser("federated");
        assertEquals(200, write(node1, user, Map.of("federatedSet", "x")).statusCode());
        long tx = xmin("SELECT xmin FROM fed_user_attribute WHERE user_id = ? AND name = 'probe'", user);
        assertMarker(user, "UserFederatedStorageProvider", "setSingleAttribute", tx);

        int before = markers(user).size();
        assertEquals(400, write(node1, user, Map.of("federatedRemove", true, "fail", true)).statusCode());
        assertEquals("x", value("SELECT value FROM fed_user_attribute WHERE user_id = ? AND name = 'probe'", user));
        assertEquals(before, markers(user).size());

        assertEquals(200, write(node1, user, Map.of("federatedRemove", true, "attribute", "witness")).statusCode());
        assertNull(value("SELECT value FROM fed_user_attribute WHERE user_id = ? AND name = 'probe'", user));
        assertMarker(user, "UserFederatedStorageProvider", "removeAttribute",
                xmin("SELECT xmin FROM user_attribute WHERE user_id = ? AND name = 'probe'", user));
        evidence("federated", user);
    }

    @Test
    @Order(3)
    void anImmediateEventSurvivesTheOuterRollbackAndAnInlineEventDoesNot() throws Exception {
        String user = createUser("events");
        assertEquals(400, write(node1, user, Map.of("event", "success", "fail", true)).statusCode());
        assertEquals(0, count("SELECT count(*) FROM event_entity WHERE user_id = ? AND type = 'UPDATE_PROFILE'", user));
        assertTrue(markers(user).stream().noneMatch(m -> m.entity().equals("EventEntity")), "the inline event rolled back with its marker");

        assertEquals(400, write(node1, user, Map.of("event", "success", "immediate", true, "fail", true)).statusCode());
        long success = xmin("SELECT xmin FROM event_entity WHERE user_id = ? AND type = 'UPDATE_PROFILE'", user);
        Marker immediate = assertMarker(user, "EventEntity", "INSERT", success);
        assertTrue(immediate.path().contains("job>event"), "the immediate event commits in a job of its own: " + immediate.path());

        assertEquals(400, write(node1, user, Map.of("event", "error", "fail", true)).statusCode());
        long error = xmin("SELECT xmin FROM event_entity WHERE user_id = ? AND type = 'UPDATE_PROFILE_ERROR'", user);
        assertMarker(user, "EventEntity", "INSERT", error);
        evidence("events", user);
    }

    @Test
    @Order(4)
    void aSingleUseWriteSurvivesTheRollbackOutsideTheDatabase() throws Exception {
        String user = createUser("single-use");
        String key = "probe-" + UUID.randomUUID();
        HttpResponse<String> response = write(node1, user, Map.of("singleUse", key, "fail", true));
        assertEquals(400, response.statusCode());
        assertTrue(MAPPER.readTree(probe(node2, "GET", "single-use/" + key, null).body()).get("present").asBoolean(),
                "Keycloak applies putIfAbsent at once and the rollback leaves it in place (R-SPI-44)");
        assertTrue(markers(key).isEmpty(), "no database writer saw it");
        LOG.info("EVIDENCE single-use key survives rollback on the other node; no database marker");
    }

    @Test
    @Order(5)
    void aRevocationCommitsWithItsMarker() throws Exception {
        String user = createUser("revocation");
        JsonNode tokens = login(node1, "revocation", "openid");
        String jti = claims(tokens.get("access_token").asText()).get("jti").asText();
        HttpResponse<String> revoke = post(node1, "revoke", Map.of("client_id", CLIENT, "token", tokens.get("access_token").asText(),
                "token_type_hint", "access_token"));
        assertEquals(200, revoke.statusCode(), revoke.body());
        long tx = xmin("SELECT xmin FROM revoked_token WHERE id = ?", jti);
        Marker marker = markers(jti).stream().filter(m -> m.entity().equals("RevokedTokenEntity")).findFirst().orElseThrow();
        assertEquals(tx, marker.tx() & LOW_32_BITS);
        LOG.info("EVIDENCE revocation path={} user={}", marker.path(), user);
    }

    @Test
    @Order(6)
    void sessionWritesCommitWithTheirMarkers() throws Exception {
        createUser("sessions");
        JsonNode tokens = login(node1, "sessions", "openid");
        String sid = claims(tokens.get("access_token").asText()).get("sid").asText();
        assertSessionRowsMarked(sid, "0");
        evidence("session-create", sid);

        JsonNode refreshed = refresh(node1, tokens.get("refresh_token").asText());
        assertSessionRowsMarked(sid, "0");
        evidence("session-refresh", sid);

        JsonNode offline = login(node1, "sessions", "openid offline_access");
        String offlineSid = claims(offline.get("access_token").asText()).get("sid").asText();
        assertSessionRowsMarked(offlineSid, "1");
        evidence("session-offline", offlineSid);

        HttpResponse<String> logout = post(node1, "logout", Map.of("client_id", CLIENT, "refresh_token", refreshed.get("refresh_token").asText()));
        assertEquals(204, logout.statusCode(), logout.body());
        await(() -> count("SELECT count(*) FROM offline_user_session WHERE user_session_id = ? AND offline_flag = '0'", sid) == 0);
        assertEquals(0, count("SELECT count(*) FROM offline_client_session WHERE user_session_id = ? AND offline_flag = '0'", sid));
        List<Marker> removals = markers(sid).stream().filter(m -> m.op().equals("DELETE") || m.op().startsWith("remove")).toList();
        assertFalse(removals.isEmpty(), "the removal left markers");
        evidence("session-logout", sid);
    }

    @Test
    @Order(7)
    void aCompetingObserverNeverSeesSessionWorkBeforeItsWriterCommits() throws Exception {
        createUser("lock-fallback");
        JsonNode tokens = login(node1, "lock-fallback", "openid");
        String sid = claims(tokens.get("access_token").asText()).get("sid").asText();
        int before = markers(sid).size();
        long xminBefore = xmin("SELECT xmin FROM offline_client_session WHERE user_session_id = ? AND offline_flag = '0'", sid);
        CompletableFuture<HttpResponse<String>> refresh;
        boolean blocked;
        try (Connection lock = jdbc()) {
            lock.setAutoCommit(false);
            try (PreparedStatement select = lock.prepareStatement(
                    "SELECT 1 FROM offline_client_session WHERE user_session_id = ? AND offline_flag = '0' FOR UPDATE")) {
                select.setString(1, sid);
                select.executeQuery().close();
            }
            refresh = postAsync(node1, "token", Map.of("grant_type", "refresh_token", "client_id", CLIENT, "refresh_token",
                    tokens.get("refresh_token").asText()));
            Thread.sleep(BEYOND_GRACE.toMillis());
            blocked = !refresh.isDone();
            assertEquals(before, observedMarkers(sid), "the observer node sees no marker of the waiting writer");
            assertEquals(before, markers(sid).size());
            lock.commit();
        }
        HttpResponse<String> response = refresh.get(2, TimeUnit.MINUTES);
        assertEquals(200, response.statusCode(), response.body());
        long xminAfter = xmin("SELECT xmin FROM offline_client_session WHERE user_session_id = ? AND offline_flag = '0'", sid);
        assertSessionRowsMarked(sid, "0");
        LOG.info("EVIDENCE lock-fallback blocked={} rowChanged={}", blocked, xminAfter != xminBefore);
        evidence("lock-fallback", sid);
    }

    @Test
    @Order(8)
    void aFailedDeferredWriteCommitsNeitherRowNorMarker() throws Exception {
        createUser("deferred-failure");
        JsonNode tokens = login(node1, "deferred-failure", "openid");
        String sid = claims(tokens.get("access_token").asText()).get("sid").asText();

        // one failure: Keycloak retries the deferred write, and only the attempt that commits leaves its marker
        String once = arm(node1, "FAIL", "PersistentClientSessionEntity", sid, "UPDATE", 1);
        HttpResponse<String> first = post(node1, "token", Map.of("grant_type", "refresh_token", "client_id", CLIENT, "refresh_token",
                tokens.get("refresh_token").asText()));
        boolean reached = reached(node1, once, 1000);
        LOG.info("EVIDENCE deferred-failure once reached={} status={}", reached, first.statusCode());
        assertSessionRowsMarked(sid, "0");
        assertUnmarkedTransactionsAbsent(sid);

        // a lasting failure: the row keeps its last committed version and no marker commits
        JsonNode current = first.statusCode() == 200 ? MAPPER.readTree(first.body()) : tokens;
        long xminBefore = xmin("SELECT xmin FROM offline_client_session WHERE user_session_id = ? AND offline_flag = '0'", sid);
        int before = markers(sid).size();
        arm(node1, "FAIL", "PersistentClientSessionEntity", sid, "UPDATE", 1000);
        HttpResponse<String> lasting = post(node1, "token", Map.of("grant_type", "refresh_token", "client_id", CLIENT, "refresh_token",
                current.get("refresh_token").asText()));
        // where Keycloak writes the refresh in the main transaction, the failed commit leaves the cache counting the token as used, so the
        // retry with it is a reuse that removes the client session; that removal must carry its markers too
        String xminAfter = value("SELECT xmin::text FROM offline_client_session WHERE user_session_id = ? AND offline_flag = '0'", sid);
        List<Marker> added = markers(sid).subList(before, markers(sid).size());
        LOG.info("EVIDENCE deferred-failure lasting status={} row={} committedMarkers={}", lasting.statusCode(),
                xminAfter == null ? "removed" : Long.parseLong(xminAfter) == xminBefore ? "unchanged" : "changed",
                added.stream().map(m -> m.entity() + ":" + m.op() + "@" + m.path()).toList());
        assertTrue(added.stream().noneMatch(m -> m.entity().equals("PersistentClientSessionEntity") && m.op().equals("UPDATE")),
                "no client session update marker without its row");
        if (xminAfter == null) {
            assertTrue(added.stream().anyMatch(m -> m.op().equals("DELETE") || m.op().startsWith("remove")), "the removal left its markers");
        } else {
            assertEquals(xminBefore, Long.parseLong(xminAfter), "the failed write left the row unchanged");
            assertSessionRowsMarked(sid, "0");
            assertUnmarkedTransactionsAbsent(sid);
        }
    }

    @Test
    @Order(9)
    void theImmediateReuseErrorCommitsBeforeTheClientSessionIsDetached() throws Exception {
        String user = createUser("reuse");
        for (String action : List.of("PAUSE", "FAIL")) {
            JsonNode tokens = login(node1, "reuse", "openid");
            String sid = claims(tokens.get("access_token").asText()).get("sid").asText();
            String reused = tokens.get("refresh_token").asText();
            refresh(node1, reused);
            int before = markers(sid).size();
            // Keycloak retries a deferred write that fails once, so only a lasting failure leaves the detach undone
            String arm = arm(node1, action, null, sid, null, action.equals("PAUSE") ? 1 : 1000);
            CompletableFuture<HttpResponse<String>> reuse = postAsync(node1, "token", Map.of("grant_type", "refresh_token", "client_id", CLIENT,
                    "refresh_token", reused));
            boolean reached = reached(node1, arm, 10_000);
            if (reached && action.equals("PAUSE")) {
                Thread.sleep(BEYOND_GRACE.toMillis());
                assertEquals(1, count("SELECT count(*) FROM event_entity WHERE session_id = ? AND type = 'REFRESH_TOKEN_ERROR'", sid),
                        "the immediate error event committed first");
                assertEquals(before, observedMarkers(sid), "the observer sees no session work of the paused writer");
                assertEquals(1, count("SELECT count(*) FROM offline_client_session WHERE user_session_id = ? AND offline_flag = '0'", sid));
                probe(node1, "POST", "arms/" + arm + "/release", "{}");
            }
            HttpResponse<String> response = reuse.get(2, TimeUnit.MINUTES);
            // a lasting failure of the deferred write fails the request after its main transaction committed
            assertTrue(response.statusCode() == 400 || action.equals("FAIL") && response.statusCode() == 500, response.body());
            await(() -> count("SELECT count(*) FROM event_entity WHERE session_id = ? AND type = 'REFRESH_TOKEN_ERROR'", sid) == 1);
            long clientSessions = count("SELECT count(*) FROM offline_client_session WHERE user_session_id = ? AND offline_flag = '0'", sid);
            List<Marker> added = markers(sid).subList(before, markers(sid).size());
            LOG.info("EVIDENCE reuse action={} reached={} clientSessions={} markers={}", action, reached, clientSessions,
                    added.stream().map(m -> m.entity() + ":" + m.op() + "@" + m.path()).toList());
            if (clientSessions == 1) {
                assertSessionRowsMarked(sid, "0");
            } else {
                assertFalse(added.isEmpty(), "the detach left its marker");
            }
            if (action.equals("FAIL") && reached) {
                assertEquals(1, clientSessions, "the failed detach rolled back with its marker");
                assertTrue(added.isEmpty());
            }
        }
        evidence("reuse", user);
    }

    @Test
    @Order(10)
    void theMirrorFlagReachesWritesInTheApplyTransactionOnly() throws Exception {
        String user = createUser("mirror");
        assertEquals(200, write(node1, user, Map.of("mirror", true, "attribute", "m")).statusCode());
        Marker suppressed = assertMarker(user, "UserModel", "setSingleAttribute",
                xmin("SELECT xmin FROM user_attribute WHERE user_id = ? AND name = 'probe'", user));
        assertTrue(suppressed.suppressed(), "the writer's own session carries the mirror flag");
        assertEquals(200, write(node1, user, Map.of("attribute", "n")).statusCode());
        assertFalse(markers(user).getLast().suppressed());

        HttpResponse<String> session = write(node1, user, Map.of("mirror", true, "userSession", true));
        assertEquals(200, session.statusCode(), session.body());
        String sid = MAPPER.readTree(session.body()).get("userSession").asText();
        await(() -> count("SELECT count(*) FROM offline_user_session WHERE user_session_id = ?", sid) == 1);
        assertSessionRowsMarked(sid, "0", false);
        for (Marker marker : markers(sid)) {
            LOG.info("EVIDENCE mirror session entity={} op={} path={} suppressed={}", marker.entity(), marker.op(), marker.path(), marker.suppressed());
        }
    }

    @Test
    @Order(11)
    void theWriterReadsTheRecordingEpochInItsOwnTransaction() throws Exception {
        String user = createUser("epoch");
        assertEquals(204, probe(node1, "POST", "epoch/7", "{}").statusCode());
        try {
            assertEquals(200, write(node1, user, Map.of("attribute", "e")).statusCode());
            assertEquals(7, markers(user).getLast().epoch());
            JsonNode tokens = login(node1, "epoch", "openid");
            String sid = claims(tokens.get("access_token").asText()).get("sid").asText();
            assertSessionRowsMarked(sid, "0");
            assertTrue(markers(sid).stream().allMatch(m -> m.epoch() == 7), "deferred session writers carry the epoch too");
        } finally {
            probe(node1, "POST", "epoch/0", "{}");
        }
    }

    @Test
    @Order(12)
    void theSessionWorkerCommitsRowsWithTheirMarkers() throws Exception {
        assumeTrue(version.startsWith("26.6."), "only 26.6 has PersistentSessionsWorker");
        createUser("worker");
        JsonNode tokens = login(node2, "worker", "openid");
        String sid = claims(tokens.get("access_token").asText()).get("sid").asText();
        await(() -> count("SELECT count(*) FROM offline_client_session WHERE user_session_id = ?", sid) == 1);
        assertSessionRowsMarked(sid, "0");
        assertTrue(markers(sid).stream().anyMatch(m -> m.path().contains("worker")), "the worker wrote the session");
        evidence("worker", sid);
    }

    @Test
    @Order(13)
    void aKilledWriterCommitsNeitherRowNorMarker() throws Exception {
        String user = createUser("killed");
        int before = markers(user).size();
        String arm = arm(node2, "PAUSE", "UserModel", user, "setSingleAttribute", 1);
        CompletableFuture<HttpResponse<String>> write = CompletableFuture.supplyAsync(() -> write(node2, user, Map.of("attribute", "k")));
        assertTrue(reached(node2, arm, 30_000));
        assertEquals(before, markers(user).size(), "the paused writer's marker is not visible");
        DockerClientFactory.instance().client().killContainerCmd(observer.getContainerId()).exec();
        await(() -> count("SELECT count(*) FROM pg_stat_activity WHERE state LIKE 'idle in transaction%'") == 0);
        assertNull(value("SELECT value FROM user_attribute WHERE user_id = ? AND name = 'probe'", user));
        assertEquals(before, markers(user).size(), "the killed writer committed no marker");
        assertTrue(write.handle((response, failure) -> failure != null || response.statusCode() >= 500).get(2, TimeUnit.MINUTES));
        LOG.info("EVIDENCE killed writer: no row, no marker");
    }

    // every committed version of the session's rows carries a marker of the same database transaction
    private void assertSessionRowsMarked(String sid, String offline) throws Exception {
        assertSessionRowsMarked(sid, offline, true);
    }

    private void assertSessionRowsMarked(String sid, String offline, boolean withClient) throws Exception {
        await(() -> count("SELECT count(*) FROM offline_user_session WHERE user_session_id = ? AND offline_flag = ?", sid, offline) == 1);
        Set<Long> marked = markers(sid).stream().map(m -> m.tx() & LOW_32_BITS).collect(Collectors.toSet());
        long user = xmin("SELECT xmin FROM offline_user_session WHERE user_session_id = ? AND offline_flag = ?", sid, offline);
        assertTrue(marked.contains(user), "user session row of transaction " + user + " has a marker: " + markers(sid));
        if (withClient) {
            await(() -> count("SELECT count(*) FROM offline_client_session WHERE user_session_id = ? AND offline_flag = ?", sid, offline) == 1);
            long client = xmin("SELECT xmin FROM offline_client_session WHERE user_session_id = ? AND offline_flag = ?", sid, offline);
            assertTrue(marked.contains(client), "client session row of transaction " + client + " has a marker: " + markers(sid));
        }
    }

    // a committed marker of an entity write names a transaction that also committed that entity's rows
    private void assertUnmarkedTransactionsAbsent(String sid) throws Exception {
        Set<Long> committed = new TreeSet<>();
        committed.add(xmin("SELECT xmin FROM offline_user_session WHERE user_session_id = ? AND offline_flag = '0'", sid));
        committed.add(xmin("SELECT xmin FROM offline_client_session WHERE user_session_id = ? AND offline_flag = '0'", sid));
        for (Marker marker : markers(sid)) {
            assertTrue(marker.op().equals("INSERT") || marker.op().equals("UPDATE") ? transactionCommittedRows(marker.tx()) : true,
                    "marker " + marker + " has committed rows " + committed);
        }
    }

    private boolean transactionCommittedRows(long tx) throws SQLException {
        try (Connection connection = jdbc(); PreparedStatement status = connection.prepareStatement("SELECT txid_status(?)")) {
            status.setLong(1, tx);
            try (ResultSet result = status.executeQuery()) {
                result.next();
                return "committed".equals(result.getString(1));
            }
        }
    }

    private Marker assertMarker(String key, String entity, String op, long tx) throws SQLException {
        List<Marker> found = markers(key).stream().filter(m -> m.entity().equals(entity) && m.op().equals(op)).toList();
        assertFalse(found.isEmpty(), entity + " " + op + " has a marker: " + markers(key));
        Marker marker = found.getLast();
        assertEquals(tx, marker.tx() & LOW_32_BITS, "marker and row commit in one transaction: " + marker);
        return marker;
    }

    private void evidence(String scenario, String key) throws SQLException {
        for (Marker marker : markers(key)) {
            LOG.info("EVIDENCE {} entity={} op={} path={} node={} suppressed={} epoch={}", scenario, marker.entity(), marker.op(), marker.path(),
                    marker.node(), marker.suppressed(), marker.epoch());
        }
    }

    private record Marker(String entity, String entityId, String owner, String op, String path, String node, boolean suppressed, long epoch,
            long tx) {
    }

    private static List<Marker> markers(String key) throws SQLException {
        try (Connection connection = jdbc(); PreparedStatement select = connection.prepareStatement(
                "SELECT entity, entity_id, owner, op, path, node, suppressed, epoch, tx FROM probe_marker WHERE owner = ? OR entity_id LIKE ? ORDER BY id")) {
            select.setString(1, key);
            select.setString(2, "%" + key + "%");
            List<Marker> markers = new ArrayList<>();
            try (ResultSet result = select.executeQuery()) {
                while (result.next()) {
                    markers.add(new Marker(result.getString(1), result.getString(2), result.getString(3), result.getString(4), result.getString(5),
                            result.getString(6), result.getBoolean(7), result.getLong(8), result.getLong(9)));
                }
            }
            return markers;
        }
    }

    // the observer node reads through its own database connection, as a competing relay would
    private int observedMarkers(String key) throws Exception {
        HttpResponse<String> response = probe(node2, "GET", "markers?key=" + URLEncoder.encode(key, StandardCharsets.UTF_8), null);
        assertEquals(200, response.statusCode(), response.body());
        return MAPPER.readTree(response.body()).size();
    }

    private static Connection jdbc() throws SQLException {
        return DriverManager.getConnection(database.getJdbcUrl(), DATABASE, secrets.databasePassword());
    }

    private static long xmin(String sql, Object... parameters) throws SQLException {
        String value = value(sql.replace("SELECT xmin", "SELECT xmin::text"), parameters);
        assertNotNull(value, "no row for " + sql);
        return Long.parseLong(value);
    }

    private static long count(String sql, Object... parameters) throws SQLException {
        return Long.parseLong(value(sql, parameters));
    }

    private static String value(String sql, Object... parameters) throws SQLException {
        try (Connection connection = jdbc(); PreparedStatement select = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                select.setObject(i + 1, parameters[i]);
            }
            try (ResultSet result = select.executeQuery()) {
                return result.next() ? result.getString(1) : null;
            }
        }
    }

    private interface Check {
        boolean holds() throws Exception;
    }

    private static void await(Check check) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!check.holds()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition did not hold within 30 s");
            }
            Thread.sleep(200);
        }
    }

    private static boolean running(KeycloakNode node) {
        return (node == node1 ? writer : observer).isRunning();
    }

    private String createUser(String username) {
        return node1.admin().create("/" + REALM + "/users", Map.of(
                "username", username,
                "enabled", true,
                "email", username + "@example.org",
                "emailVerified", true,
                "firstName", "Probe",
                "lastName", "User",
                "credentials", List.of(Map.of("type", "password", "value", secrets.userPassword(), "temporary", false))));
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

    private static String arm(KeycloakNode node, String action, String entity, String entityId, String op, int times) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("action", action);
        body.put("entity", entity);
        body.put("entityId", entityId);
        body.put("op", op);
        body.put("times", times);
        HttpResponse<String> response = probe(node, "POST", "arms", MAPPER.writeValueAsString(body));
        assertEquals(200, response.statusCode(), response.body());
        return MAPPER.readTree(response.body()).get("id").asText();
    }

    private static boolean reached(KeycloakNode node, String arm, long timeoutMillis) throws Exception {
        HttpResponse<String> response = probe(node, "GET", "arms/" + arm + "/reached?timeoutMillis=" + timeoutMillis, null);
        assertEquals(200, response.statusCode(), response.body());
        return MAPPER.readTree(response.body()).get("reached").asBoolean();
    }

    private JsonNode login(KeycloakNode node, String username, String scope) throws Exception {
        HttpResponse<String> response = post(node, "token", Map.of("grant_type", "password", "client_id", CLIENT, "username", username,
                "password", secrets.userPassword(), "scope", scope));
        assertEquals(200, response.statusCode(), response.body());
        return MAPPER.readTree(response.body());
    }

    private JsonNode refresh(KeycloakNode node, String refreshToken) throws Exception {
        HttpResponse<String> response = post(node, "token", Map.of("grant_type", "refresh_token", "client_id", CLIENT, "refresh_token", refreshToken));
        assertEquals(200, response.statusCode(), response.body());
        return MAPPER.readTree(response.body());
    }

    private static JsonNode claims(String jwt) throws Exception {
        return MAPPER.readTree(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]));
    }

    private HttpResponse<String> post(KeycloakNode node, String endpoint, Map<String, String> form) throws Exception {
        return postAsync(node, endpoint, form).get(2, TimeUnit.MINUTES);
    }

    private CompletableFuture<HttpResponse<String>> postAsync(KeycloakNode node, String endpoint, Map<String, String> form) {
        String body = form.entrySet().stream()
                .map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        return http.sendAsync(HttpRequest.newBuilder(URI.create(node.baseUrl() + "/realms/" + REALM + "/protocol/openid-connect/" + endpoint))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .timeout(Duration.ofMinutes(2))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
