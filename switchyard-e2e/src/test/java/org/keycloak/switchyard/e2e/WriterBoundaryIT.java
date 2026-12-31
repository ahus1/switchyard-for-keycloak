// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
import java.sql.Statement;
import java.sql.Types;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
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
import org.keycloak.switchyard.common.ClientSessionSnapshot;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.FederatedUserUpsert;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.common.StoredEvent;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.UserUpsert;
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
 * and never without them, on the ordinary, nested and deferred paths, after rollbacks, injected failures and a killed node.
 * Each case logs the paths it saw as {@code EVIDENCE} lines for the plan.
 * <p>
 * Only the Maven profile {@code extended} runs it; {@code -Dkeycloak.blue.version} selects the version under test.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class WriterBoundaryIT {

    private static final Logger LOG = LoggerFactory.getLogger(WriterBoundaryIT.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** The realm that {@link Sealing} and {@link SharedEnvironment#apply} name, so the extension applies batches to the probe's realm. */
    private static final String REALM = SwitchyardEnvironment.REALM;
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
    private static ImageFromDockerfile image;
    // the state the staged receipts admit in, seeded until the marker barrier of T-428 commits it
    private static final String STATE_EPOCH = UUID.randomUUID().toString();
    private static SwitchyardBatch lastApplied;
    private static SwitchyardBatch replayable;
    private static List<SwitchyardPayload> replayablePayloads;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(() -> CONTAINERS.stream()
            .filter(GenericContainer::isRunning)
            .map(container -> "=== " + container.getNetworkAliases() + "\n" + container.getLogs())
            .collect(Collectors.joining("\n")));

    @BeforeAll
    static void start() throws SQLException {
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
        image = SwitchyardEnvironment.imageBuild("switchyard-probe-e2e-" + E2eSettings.imageTag(version))
                .withFileFromPath("switchyard-e2e-providers.jar", settings.e2eProvidersJar())
                .withFileFromPath("switchyard-spi.jar", settings.spiJar())
                .withDockerfileFromBuilder(builder -> builder.from(base)
                        .copy("switchyard-e2e-providers.jar", "/opt/keycloak/providers/")
                        // the extension's apply endpoint is the target writer under test (T-406)
                        .copy("switchyard-spi.jar", "/opt/keycloak/providers/")
                        // Keycloak decides at build time whether the probe's providers are supported; each node names itself at runtime
                        .env("PROBE_NODE", "build")
                        .run("/opt/keycloak/bin/kc.sh build --db=postgres --health-enabled=true"));
        writer = keycloak(image, "node1", Map.of());
        node1 = new KeycloakNode("node1", writer, secrets.adminClientSecret());
        observer = keycloak(image, "node2", Map.of());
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
        seedState("RECORDING", STATE_EPOCH, UUID.randomUUID().toString());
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
            if (running(node)) {
                probe(node, "DELETE", "arms", "{}");
                probe(node, "DELETE", "capture", "{}");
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
    @Order(13)
    void anAppliedBatchCommitsEveryChangeInTheTransactionOfItsReceipt() throws Exception {
        String userId = UUID.randomUUID().toString();
        String sid = UUID.randomUUID().toString();
        int now = now();
        long since = lastMarker();
        HttpResponse<String> response = apply(upsert(userId, "applied", "Applied", List.of()), sync(sid, userId, "applied", now, now, Map.of()));
        assertEquals(200, response.statusCode(), response.body());
        await(() -> count("SELECT count(*) FROM offline_client_session WHERE user_session_id = ?", sid) == 1);
        assertAppliedTogether("apply-new", since, userId, sid, Map.of(
                "user", xmin("SELECT xmin FROM user_entity WHERE id = ?", userId),
                "userSession", xmin("SELECT xmin FROM offline_user_session WHERE user_session_id = ? AND offline_flag = '0'", sid),
                "clientSession", xmin("SELECT xmin FROM offline_client_session WHERE user_session_id = ? AND offline_flag = '0'", sid)),
                Set.of("clientSession"));
        await(() -> observedSession(node2, userId, sid) != null);
    }

    @Test
    @Order(14)
    void anAppliedUpdateCommitsInTheTransactionOfItsReceiptAndIsVisibleOnTheOtherNode() throws Exception {
        String userId = UUID.randomUUID().toString();
        String sid = UUID.randomUUID().toString();
        int now = now() - 60;
        assertEquals(200, apply(upsert(userId, "updated", "Updated", List.of()), sync(sid, userId, "updated", now, now, Map.of())).statusCode());
        await(() -> count("SELECT count(*) FROM offline_client_session WHERE user_session_id = ?", sid) == 1);
        // the other node caches the session as it was, so a stale entry would show the old refresh time
        await(() -> observedSession(node2, userId, sid) != null);

        long since = lastMarker();
        HttpResponse<String> response = apply(upsert(userId, "updated", "Changed", List.of()), sync(sid, userId, "updated", now, now + 30,
                Map.of("probe", "1")));
        assertEquals(200, response.statusCode(), response.body());
        await(() -> "1".equals(value("SELECT data::jsonb->'notes'->>'probe' FROM offline_user_session WHERE user_session_id = ? AND offline_flag = '0'",
                sid)));
        assertAppliedTogether("apply-update", since, userId, sid, Map.of(
                "user", xmin("SELECT xmin FROM user_entity WHERE id = ?", userId),
                "userSession", xmin("SELECT xmin FROM offline_user_session WHERE user_session_id = ? AND offline_flag = '0'", sid)),
                version.startsWith("26.6.") ? Set.of("userSession") : Set.of());
        long expected = (now + 30) * 1000L;
        await(() -> {
            JsonNode observed = observedSession(node2, userId, sid);
            return observed != null && observed.path("lastAccess").asLong() == expected;
        });
    }

    @Test
    @Order(15)
    void anAppliedLogoutCommitsInTheTransactionOfItsReceipt() throws Exception {
        String userId = UUID.randomUUID().toString();
        String sid = UUID.randomUUID().toString();
        int now = now();
        assertEquals(200, apply(upsert(userId, "removed", "Removed", List.of()), sync(sid, userId, "removed", now, now, Map.of())).statusCode());
        await(() -> count("SELECT count(*) FROM offline_client_session WHERE user_session_id = ?", sid) == 1);
        await(() -> observedSession(node2, userId, sid) != null);

        long since = lastMarker();
        HttpResponse<String> response = apply(upsert(userId, "removed", "Removed", List.of()), new SessionLogout(sid, userId));
        assertEquals(200, response.statusCode(), response.body());
        await(() -> count("SELECT count(*) FROM offline_user_session WHERE user_session_id = ?", sid) == 0
                && count("SELECT count(*) FROM offline_client_session WHERE user_session_id = ?", sid) == 0);
        // a removed row has no xmin left; the transactions of its DELETE markers stand for it
        Map<String, Long> rows = new LinkedHashMap<>();
        for (Marker marker : markersSince(since, sid)) {
            if (marker.op().equals("DELETE")) {
                rows.put(marker.entity() + ":DELETE", marker.tx() & LOW_32_BITS);
            }
        }
        assertFalse(rows.isEmpty(), "the removal left its DELETE markers: " + markersSince(since, sid));
        assertAppliedTogether("apply-logout", since, userId, sid, rows, version.startsWith("26.6.") ? rows.keySet() : Set.of());
        await(() -> observedSession(node2, userId, sid) == null);
    }

    @Test
    @Order(16)
    void aRejectedLaterItemCommitsNothingOfItsBatch() throws Exception {
        String userId = UUID.randomUUID().toString();
        String sid = UUID.randomUUID().toString();
        int now = now();
        HttpResponse<String> response = apply(upsert(userId, "rejected", "Rejected", List.of()), sync(sid, userId, "rejected", now, now, Map.of()),
                upsert(userId, "rejected", "Rejected", List.of("no-such-role")));
        assertEquals(409, response.statusCode(), response.body());
        // a deferred session write runs only when its transaction commits, so give it the time it would take
        Thread.sleep(BEYOND_GRACE.toMillis());
        LOG.info("EVIDENCE apply-rejected status={} receipts={} user={} sessions={}", response.statusCode(), receipts(),
                count("SELECT count(*) FROM user_entity WHERE id = ?", userId),
                count("SELECT count(*) FROM offline_user_session WHERE user_session_id = ?", sid));
        assertEquals(List.of(), receipts(), "a rejected batch commits no receipt");
        assertEquals(0, count("SELECT count(*) FROM user_entity WHERE id = ?", userId));
        assertEquals(0, count("SELECT count(*) FROM offline_user_session WHERE user_session_id = ?", sid));
        assertEquals(0, count("SELECT count(*) FROM offline_client_session WHERE user_session_id = ?", sid));
    }

    @Test
    @Order(17)
    void aFailedChangeCommitsNeitherTheReceiptNorAnyOtherChangeOfItsBatch() throws Exception {
        List<String> escapes = new ArrayList<>();
        for (String[] effect : new String[][] {{"UserEntity", "INSERT", "user"}, {"PersistentUserSessionEntity", "INSERT", "session"},
                {"PersistentClientSessionEntity", "INSERT", "session"}}) {
            String userId = UUID.randomUUID().toString();
            String sid = UUID.randomUUID().toString();
            int now = now();
            arm(node1, "FAIL", effect[0], effect[2].equals("user") ? userId : sid, effect[1], 1000);
            HttpResponse<String> response;
            try {
                response = apply(upsert(userId, "failed-" + effect[0].toLowerCase(Locale.ROOT), "Failed", List.of()),
                        sync(sid, userId, "failed-" + effect[0].toLowerCase(Locale.ROOT), now, now, Map.of()));
                Thread.sleep(BEYOND_GRACE.toMillis());
            } finally {
                probe(node1, "DELETE", "arms", null);
            }
            long users = count("SELECT count(*) FROM user_entity WHERE id = ?", userId);
            long sessions = count("SELECT count(*) FROM offline_user_session WHERE user_session_id = ?", sid);
            long clients = count("SELECT count(*) FROM offline_client_session WHERE user_session_id = ?", sid);
            List<Long> receipts = receipts();
            LOG.info("EVIDENCE apply-failed {} {} status={} receipts={} user={} userSession={} clientSession={}", effect[0], effect[1],
                    response.statusCode(), receipts.size(), users, sessions, clients);
            if (response.statusCode() == 200 || !receipts.isEmpty() || users + sessions + clients > 0) {
                escapes.add(effect[0] + " " + effect[1] + ": status " + response.statusCode() + ", receipts " + receipts.size() + ", user " + users
                        + ", userSession " + sessions + ", clientSession " + clients);
            }
        }
        // Keycloak's own deferred client-session insert fails after the receipt committed, as it would after a native login
        assertEquals(List.of("PersistentClientSessionEntity INSERT: status 500, receipts 1, user 1, userSession 1, clientSession 0"), escapes,
                "only Keycloak's deferred client-session insert commits apart from the batch");
    }

    @Test
    @Order(18)
    void aWriterRecordsItsUserObligationsInItsOwnTransaction() throws Exception {
        String user = createUser("outbox-user");
        String epoch = recording();
        assertEquals(200, write(node1, user, Map.of("attribute", "a")).statusCode());
        long tx = xmin("SELECT xmin FROM user_attribute WHERE user_id = ? AND name = 'probe'", user);
        Obligation upsert = obligations(epoch).stream().filter(o -> o.kind().equals(UserUpsert.TYPE) && o.owner().equals("user:" + user))
                .findFirst().orElseThrow();
        assertEquals(tx, upsert.tx(), "the obligation commits in the transaction of its write");
        assertNull(upsert.header(), "a snapshot is read again when it is sent, so it is stored without a sealed header");

        int before = obligations(epoch).size();
        assertEquals(400, write(node1, user, Map.of("attribute", "b", "fail", true)).statusCode());
        assertEquals(before, obligations(epoch).size(), "a rolled back write leaves no obligation");

        assertEquals(200, write(node1, user, Map.of("federatedSet", "x")).statusCode());
        long federated = xmin("SELECT xmin FROM fed_user_attribute WHERE user_id = ? AND name = 'probe'", user);
        assertTrue(obligations(epoch).stream().anyMatch(o -> o.kind().equals(FederatedUserUpsert.TYPE) && o.tx() == federated));
        LOG.info("EVIDENCE capture-user obligations={}", obligations(epoch));
    }

    @Test
    @Order(19)
    void aSealingFailureRollsBackItsWriter() throws Exception {
        String user = createUser("outbox-sealing");
        String epoch = recording();
        assertEquals(204, probe(node1, "POST", "capture/sealing", "{\"fail\":true}").statusCode());
        HttpResponse<String> response = write(node1, user, Map.of("attribute", "sealed", "event", "success"));
        assertNotEquals(200, response.statusCode(), response.body());
        assertNull(value("SELECT value FROM user_attribute WHERE user_id = ? AND name = 'probe'", user), "the write rolled back with its obligations");
        assertEquals(0, count("SELECT count(*) FROM event_entity WHERE user_id = ? AND type = 'UPDATE_PROFILE'", user));
        assertTrue(obligations(epoch).stream().noneMatch(o -> o.owner().equals("user:" + user)));
        LOG.info("EVIDENCE capture-sealing-failure status={}", response.statusCode());
    }

    @Test
    @Order(20)
    void anImmediateEventAndASingleUseWriteSurviveTheRollbackInGroupsOfTheirOwn() throws Exception {
        String user = createUser("outbox-survivors");
        String key = "probe-secret-" + UUID.randomUUID();
        String detail = "probe-detail-" + UUID.randomUUID();
        String epoch = recording();
        HttpResponse<String> response = write(node1, user, Map.of("attribute", "lost", "event", "success", "immediate", true, "eventDetail", detail,
                "singleUse", key, "fail", true));
        assertEquals(400, response.statusCode(), response.body());

        List<Obligation> obligations = obligations(epoch);
        assertTrue(obligations.stream().noneMatch(o -> o.kind().equals(UserUpsert.TYPE) && o.owner().equals("user:" + user)),
                "the outer write rolled back");
        long eventTx = xmin("SELECT xmin FROM event_entity WHERE user_id = ? AND type = 'UPDATE_PROFILE'", user);
        Obligation event = obligations.stream().filter(o -> o.kind().equals(StoredEvent.TYPE) && o.tx() == eventTx).findFirst().orElseThrow();
        Obligation singleUse = obligations.stream().filter(o -> o.kind().equals(SingleUsePut.TYPE)).findFirst().orElseThrow();
        assertNotEquals(event.group(), singleUse.group());
        assertNotNull(event.header());
        assertNotNull(singleUse.header());
        assertTrue(singleUse.owner().startsWith("single-use:") && !singleUse.owner().contains(key));

        for (Obligation obligation : obligations) {
            assertFalse(obligation.toString().contains(key), "the single-use key is sealed");
            assertFalse(obligation.toString().contains(detail), "the event's detail is sealed");
        }
        String logs = writer.getLogs() + observer.getLogs();
        assertFalse(logs.contains(key), "no log names the single-use key");
        assertFalse(logs.contains(detail), "no log names the event's detail");
        LOG.info("EVIDENCE capture-survivors event-group={} single-use-group={}", event.group(), singleUse.group());
    }

    @Test
    @Order(21)
    void sessionRowWritesRecordSessionSnapshots() throws Exception {
        String userId = createUser("outbox-sessions");
        String epoch = recording();
        JsonNode tokens = login(node1, "outbox-sessions", "openid");
        String sid = claims(tokens.get("access_token").asText()).get("sid").asText();
        long created = sessionObligations(epoch, sid);
        assertTrue(created > 0, "the login recorded its session");
        long tx = xmin("SELECT xmin FROM offline_user_session WHERE user_session_id = ? AND offline_flag = '0'", sid);
        assertTrue(obligations(epoch).stream().anyMatch(o -> o.owner().equals("session:" + sid) && o.tx() == tx));

        JsonNode refreshed = refresh(node1, tokens.get("refresh_token").asText());
        // R-SPI-123: the refresh's snapshot replaces the login's, so the session keeps one obligation, of a later transaction
        await(() -> obligations(epoch).stream().anyMatch(o -> o.kind().equals(SessionSync.TYPE) && o.owner().equals("session:" + sid) && o.tx() != tx));
        long afterRefresh = sessionObligations(epoch, sid);

        HttpResponse<String> logout = post(node1, "logout", Map.of("client_id", CLIENT, "refresh_token", refreshed.get("refresh_token").asText()));
        assertEquals(204, logout.statusCode(), logout.body());
        // D-380: the delete of the session's row seals its logout
        await(() -> obligations(epoch).stream().anyMatch(o -> o.kind().equals(SessionLogout.TYPE) && o.owner().equals("session:" + sid)));
        LOG.info("EVIDENCE capture-sessions created={} refreshed={} final={}", created, afterRefresh, sessionObligations(epoch, sid));

        // R-APL-40: the controller never confirms the logout here, so a sync of the other cluster that crossed it is refused and does not bring the session back
        int now = now();
        HttpResponse<String> crossed;
        try {
            // the refusal looks for the logout in the epoch of the batch, which is the probe's here
            seedState("RECORDING", epoch, UUID.randomUUID().toString());
            crossed = apply(node1, protectedBatch(epoch, null, List.of(sync(sid, userId, "outbox-sessions", now, now, Map.of()))));
        } finally {
            seedState("RECORDING", STATE_EPOCH, UUID.randomUUID().toString());
        }
        assertEquals(409, crossed.statusCode(), crossed.body());
        assertTrue(crossed.body().contains("CROSSING_CHANGE"), crossed.body());
        assertEquals(0, count("SELECT count(*) FROM offline_user_session WHERE user_session_id = ?", sid));
        assertNull(observedSession(node1, userId, sid));
    }

    @Test
    @Order(22)
    void anAppliedBatchRecordsNoObligations() throws Exception {
        String epoch = recording();
        String userId = UUID.randomUUID().toString();
        String sid = UUID.randomUUID().toString();
        int now = now();
        assertEquals(200, apply(upsert(userId, "outbox-applied", "Applied", List.of()), sync(sid, userId, "outbox-applied", now, now, Map.of()))
                .statusCode());
        await(() -> count("SELECT count(*) FROM offline_client_session WHERE user_session_id = ?", sid) == 1);
        assertTrue(obligations(epoch).stream().noneMatch(o -> o.owner().equals("user:" + userId) || o.owner().equals("session:" + sid)),
                "an inbound apply is not recorded again (C-7)");
    }

    @Test
    @Order(23)
    void aRealmWideSessionRemovalIsRefusedWhileRecording() throws Exception {
        String user = createUser("outbox-realm-logout");
        JsonNode tokens = login(node1, "outbox-realm-logout", "openid");
        String sid = claims(tokens.get("access_token").asText()).get("sid").asText();
        recording();
        HttpResponse<String> response = write(node1, user, Map.of("removeRealmSessions", true));
        assertNotEquals(200, response.statusCode(), response.body());
        assertEquals(1, count("SELECT count(*) FROM offline_user_session WHERE user_session_id = ? AND offline_flag = '0'", sid));
        LOG.info("EVIDENCE capture-realm-logout status={}", response.statusCode());
    }

    @Test
    @Order(24)
    void aBatchRetriedOnBothNodesAppliesOnceWithOneReceiptPerObligation() throws Exception {
        String userId = UUID.randomUUID().toString();
        List<SwitchyardPayload> payloads = List.of(upsert(userId, "concurrent", "Concurrent", List.of()),
                upsert(userId, "concurrent", "Concurrent2", List.of()));
        SwitchyardBatch batch = protectedBatch(STATE_EPOCH, null, payloads);
        lastApplied = batch;
        CompletableFuture<HttpResponse<String>> first = CompletableFuture.supplyAsync(() -> apply(node1, batch));
        CompletableFuture<HttpResponse<String>> second = CompletableFuture.supplyAsync(() -> apply(node2, batch));
        HttpResponse<String> one = first.get(2, TimeUnit.MINUTES);
        HttpResponse<String> other = second.get(2, TimeUnit.MINUTES);
        List<Long> receipts = receipts();
        long user = xmin("SELECT xmin FROM user_entity WHERE id = ?", userId);
        LOG.info("EVIDENCE apply-concurrent node1={} node2={} receiptRows={} receiptTx={} userTx={}", one.statusCode(), other.statusCode(),
                receiptRows(batch), receipts, user);
        assertEquals(200, one.statusCode(), one.body());
        assertEquals(200, other.statusCode(), other.body());
        assertEquals(2, receiptRows(batch), "one receipt per obligation");
        assertEquals(List.of(user), receipts, "the receipts commit with the batch's effects in one transaction");
        assertEquals("Concurrent2", value("SELECT first_name FROM user_entity WHERE id = ?", userId), "both items applied, in order");
        replayable = batch;
        replayablePayloads = payloads;
    }

    @Test
    @Order(25)
    void staleRelabelledUnprotectedOrPrematureWorkChangesNothing() throws Exception {
        String userId = UUID.randomUUID().toString();
        List<SwitchyardPayload> payloads = List.of(upsert(userId, "refused", "Refused", List.of()));
        SwitchyardBatch stale = protectedBatch(UUID.randomUUID().toString(), null, payloads);
        SwitchyardBatch current = protectedBatch(STATE_EPOCH, null, payloads);
        Map<String, Integer> statuses = new LinkedHashMap<>();
        statuses.put("stale", apply(node1, stale).statusCode());
        statuses.put("relabelled", apply(node1, withEpoch(stale, STATE_EPOCH)).statusCode());
        statuses.put("unprotected", apply(node1, withEpoch(current, null)).statusCode());
        statuses.put("ownSource", apply(node1, from(current, ClusterName.GREEN)).statusCode());
        statuses.put("noDeadline", SharedEnvironment.apply(node1, "switchyard", secrets.switchyardSecret(), current, null).statusCode());
        try {
            // a premature clone: the epoch without its marker
            seedState("RECORDING", STATE_EPOCH, null);
            statuses.put("premature", apply(node1, current).statusCode());
            seedState("SLEEPING", null, null);
            statuses.put("sleeping", apply(node1, current).statusCode());
        } finally {
            seedState("RECORDING", STATE_EPOCH, UUID.randomUUID().toString());
        }
        LOG.info("EVIDENCE apply-refused {} user={} receipts={}", statuses, count("SELECT count(*) FROM user_entity WHERE id = ?", userId),
                receiptRows(stale) + receiptRows(current));
        assertEquals(Map.of("stale", 409, "relabelled", 422, "unprotected", 400, "ownSource", 400, "noDeadline", 400, "premature", 409, "sleeping", 409),
                statuses);
        assertEquals(0, count("SELECT count(*) FROM user_entity WHERE id = ?", userId));
        assertEquals(0, receiptRows(stale) + receiptRows(current), "a refused batch commits no receipt");
        // a refusal leaves the obligation to its retry
        lastApplied = current;
        assertEquals(200, apply(node1, current).statusCode());
        assertEquals(1, count("SELECT count(*) FROM user_entity WHERE id = ?", userId));
    }

    @Test
    @Order(26)
    void aSleepWaitsForAnAdmittedApplyAndRefusesTheNext() throws Exception {
        String userId = UUID.randomUUID().toString();
        SwitchyardBatch batch = protectedBatch(STATE_EPOCH, null, List.of(upsert(userId, "fenced", "Fenced", List.of())));
        lastApplied = batch;
        String arm = arm(node1, "PAUSE", "UserEntity", userId, "INSERT", 1);
        try {
            CompletableFuture<HttpResponse<String>> applying = CompletableFuture.supplyAsync(() -> apply(node1, batch));
            assertTrue(reached(node1, arm, 30_000));
            CompletableFuture<Void> sleep = CompletableFuture.runAsync(WriterBoundaryIT::sleepTarget);
            Thread.sleep(2_000);
            boolean waited = !sleep.isDone();
            probe(node1, "POST", "arms/" + arm + "/release", null);
            HttpResponse<String> response = applying.get(1, TimeUnit.MINUTES);
            sleep.get(1, TimeUnit.MINUTES);
            HttpResponse<String> next = apply(node1, protectedBatch(STATE_EPOCH, null, List.of(upsert(userId, "fenced", "Next", List.of()))));
            LOG.info("EVIDENCE apply-before-sleep sleepWaited={} apply={} next={} receiptTx={} userTx={}", waited, response.statusCode(),
                    next.statusCode(), receipts(), xmin("SELECT xmin FROM user_entity WHERE id = ?", userId));
            assertTrue(waited, "the sleep waits for the stripes of the admitted apply");
            assertEquals(200, response.statusCode(), response.body());
            assertEquals(List.of(xmin("SELECT xmin FROM user_entity WHERE id = ?", userId)), receipts());
            assertEquals(409, next.statusCode(), next.body());
            assertEquals("Fenced", value("SELECT first_name FROM user_entity WHERE id = ?", userId));
        } finally {
            seedState("RECORDING", STATE_EPOCH, UUID.randomUUID().toString());
        }
    }

    @Test
    @Order(27)
    void anApplyThatMeetsAHeldSleepRetriesAndIsRefused() throws Exception {
        String userId = UUID.randomUUID().toString();
        SwitchyardBatch batch = protectedBatch(STATE_EPOCH, null, List.of(upsert(userId, "after-sleep", "AfterSleep", List.of())));
        try (Connection connection = jdbc()) {
            connection.setAutoCommit(false);
            lockForSleep(connection);
            CompletableFuture<HttpResponse<String>> applying = CompletableFuture.supplyAsync(() -> apply(node1, batch));
            Thread.sleep(2_000);
            boolean waited = !applying.isDone();
            sleep(connection);
            connection.commit();
            HttpResponse<String> response = applying.get(1, TimeUnit.MINUTES);
            LOG.info("EVIDENCE apply-after-sleep applyWaited={} apply={} user={} receipts={}", waited, response.statusCode(),
                    count("SELECT count(*) FROM user_entity WHERE id = ?", userId), receiptRows(batch));
            assertTrue(waited, "the apply retries while the sleep holds the stripes");
            assertEquals(409, response.statusCode(), response.body());
            assertEquals(0, count("SELECT count(*) FROM user_entity WHERE id = ?", userId));
            assertEquals(0, receiptRows(batch));
        } finally {
            seedState("RECORDING", STATE_EPOCH, UUID.randomUUID().toString());
        }
    }

    @Test
    @Order(30)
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

    @Test
    @Order(31)
    void aReplayWithANewBatchIdAfterRestartKeepsTheTargetsNewerChange() throws Exception {
        assumeTrue(replayable != null, "needs the batch of case 24");
        observer = keycloak(image, "node2", Map.of());
        node2 = new KeycloakNode("node2", observer, secrets.adminClientSecret());
        String userId = replayablePayloads.getFirst().userId();
        // the target changes the key after the switch, and the source never learnt that its batch applied
        Map<String, Object> user = MAPPER.convertValue(node2.admin().get("/" + REALM + "/users/" + userId), MAPPER.getTypeFactory()
                .constructMapType(LinkedHashMap.class, String.class, Object.class));
        user.put("firstName", "Target");
        node2.admin().put("/" + REALM + "/users/" + userId, user);
        SwitchyardBatch replay = protectedBatch(STATE_EPOCH, obligationIds(replayable), replayablePayloads);
        HttpResponse<String> response = apply(node2, replay);
        String afterReplay = value("SELECT first_name FROM user_entity WHERE id = ?", userId);
        lastApplied = protectedBatch(STATE_EPOCH, null, List.of(upsert(userId, "concurrent", "Distinct", List.of())));
        HttpResponse<String> distinct = apply(node2, lastApplied);
        String afterDistinct = value("SELECT first_name FROM user_entity WHERE id = ?", userId);
        LOG.info("EVIDENCE apply-replay replay={} firstName={} receiptRows={} distinct={} firstName={}", response.statusCode(), afterReplay,
                receiptRows(replay), distinct.statusCode(), afterDistinct);
        assertNotEquals(replayable.batchId(), replay.batchId());
        assertEquals(200, response.statusCode(), response.body());
        assertEquals("Target", afterReplay, "the replayed obligation does not overwrite the target's newer change");
        assertEquals(2, receiptRows(replay));
        // R-APL-41: the serving target's own change of the user, which the other cluster has not confirmed, refuses a distinct obligation
        assertEquals(409, distinct.statusCode(), distinct.body());
        assertTrue(distinct.body().contains("serving"), distinct.body());
        assertEquals("Target", afterDistinct, "the serving target's newer change stays");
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

    private record Obligation(String kind, String group, String owner, String item, String header, long tx) {
    }

    // a fresh epoch per case keeps its obligations apart from those of earlier cases
    private static String recording() throws Exception {
        String epoch = UUID.randomUUID().toString();
        HttpResponse<String> response = probe(node1, "POST", "capture", MAPPER.writeValueAsString(Map.of("epoch", epoch, "route", "PROXY")));
        assertEquals(204, response.statusCode(), response.body());
        return epoch;
    }

    private static List<Obligation> obligations(String epoch) throws SQLException {
        try (Connection connection = jdbc(); PreparedStatement select = connection.prepareStatement("SELECT kind, group_id, owner_key, sealed_item,"
                + " sealed_header, xmin::text FROM switchyard_outbox WHERE epoch = ? ORDER BY group_id, group_position")) {
            select.setString(1, epoch);
            List<Obligation> obligations = new ArrayList<>();
            try (ResultSet result = select.executeQuery()) {
                while (result.next()) {
                    obligations.add(new Obligation(result.getString(1), result.getString(2), result.getString(3), result.getString(4), result.getString(5),
                            Long.parseLong(result.getString(6))));
                }
            }
            return obligations;
        }
    }

    private static long sessionObligations(String epoch, String sid) throws SQLException {
        return obligations(epoch).stream().filter(o -> o.kind().equals(SessionSync.TYPE) && o.owner().equals("session:" + sid)).count();
    }

    private record Marker(String entity, String entityId, String owner, String op, String path, String node, boolean suppressed, long epoch,
            long tx) {
    }

    // every change of the apply committed in the one transaction that committed its receipt, and none of its markers lost the mirror flag;
    // the rows in deferred are Keycloak's own deferred session writes, which commit in a later transaction of their own
    private void assertAppliedTogether(String scenario, long since, String userId, String sid, Map<String, Long> rows, Set<String> deferred)
            throws Exception {
        List<Long> receipts = receipts();
        List<Marker> markers = new ArrayList<>(markersSince(since, userId));
        markersSince(since, sid).stream().filter(m -> !markers.contains(m)).forEach(markers::add);
        LOG.info("EVIDENCE {} receipts={} rows={}", scenario, receipts, rows);
        for (Marker marker : markers) {
            LOG.info("EVIDENCE {} entity={} op={} path={} suppressed={} receiptTx={}", scenario, marker.entity(), marker.op(), marker.path(),
                    marker.suppressed(), receipts.contains(marker.tx() & LOW_32_BITS));
        }
        assertEquals(1, receipts.size(), "one receipt per applied batch: " + receipts);
        rows.forEach((row, tx) -> {
            if (deferred.contains(row)) {
                assertNotEquals(receipts.getFirst(), tx, row + " commits after the receipt, as measured");
            } else {
                assertEquals(receipts.getFirst(), tx, row + " commits with the receipt");
            }
        });
        List<Marker> outside = markers.stream().filter(m -> !receipts.contains(m.tx() & LOW_32_BITS)).toList();
        assertEquals(deferred.isEmpty(), outside.isEmpty(), "only the measured deferred writes commit outside the receipt: " + outside);
        assertTrue(markers.stream().filter(m -> !outside.contains(m)).allMatch(Marker::suppressed),
                "every change in the receipt's transaction carries the mirror flag: " + markers);
    }

    // the transactions that committed the receipts of the last applied batch's obligations
    private static List<Long> receipts() throws SQLException {
        return receipts(lastApplied);
    }

    private static List<Long> receipts(SwitchyardBatch batch) throws SQLException {
        List<Long> receipts = new ArrayList<>();
        try (Connection connection = jdbc(); PreparedStatement select = connection.prepareStatement(
                "SELECT DISTINCT xmin::text FROM switchyard_receipt WHERE epoch = ? AND obligation_id = ANY (?)")) {
            select.setString(1, batch.recordingEpoch());
            select.setArray(2, connection.createArrayOf("varchar", obligationIds(batch).toArray()));
            try (ResultSet result = select.executeQuery()) {
                while (result.next()) {
                    receipts.add(Long.parseLong(result.getString(1)) & LOW_32_BITS);
                }
            }
        }
        return receipts;
    }

    private static long receiptRows(SwitchyardBatch batch) throws SQLException {
        try (Connection connection = jdbc(); PreparedStatement select = connection.prepareStatement(
                "SELECT count(*) FROM switchyard_receipt WHERE obligation_id = ANY (?)")) {
            select.setArray(1, connection.createArrayOf("varchar", obligationIds(batch).toArray()));
            try (ResultSet result = select.executeQuery()) {
                result.next();
                return result.getLong(1);
            }
        }
    }

    private static List<String> obligationIds(SwitchyardBatch batch) {
        return batch.items().stream().map(SwitchyardItem::obligationId).toList();
    }

    // a sleep as StateStore.commit runs it: the state row, then every epoch guard stripe in order, then the sleeping state
    private static void sleepTarget() {
        try (Connection connection = jdbc()) {
            connection.setAutoCommit(false);
            lockForSleep(connection);
            sleep(connection);
            connection.commit();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void lockForSleep(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("SELECT id FROM switchyard_state WHERE id = 'switchyard' FOR UPDATE");
            statement.execute("SELECT stripe FROM switchyard_epoch_guard ORDER BY stripe FOR UPDATE");
        }
    }

    private static void sleep(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE switchyard_state SET capture_mode = 'SLEEPING', active_source = NULL, epoch = NULL, clone_marker = NULL,"
                    + " clone_marked_at = NULL, clone_verified = NULL, version = version + 1");
        }
    }

    /** Stores the target's state directly, as a wake and the marker barrier would; {@code SLEEPING} clears the epoch and marker. */
    private static void seedState(String mode, String epoch, String marker) throws SQLException {
        boolean recording = mode.equals("RECORDING");
        try (Connection connection = jdbc(); PreparedStatement upsert = connection.prepareStatement("""
                INSERT INTO switchyard_state (id, generation, destination, capture_mode, route, decided_at, active_source, epoch, clone_marker,
                    clone_marked_at, clone_verified, version)
                VALUES ('switchyard', 1, 'GREEN', ?, 'PROXY', ?, ?, ?, ?, ?, ?, 0)
                ON CONFLICT (id) DO UPDATE SET capture_mode = excluded.capture_mode, active_source = excluded.active_source, epoch = excluded.epoch,
                    clone_marker = excluded.clone_marker, clone_marked_at = excluded.clone_marked_at, clone_verified = excluded.clone_verified,
                    version = switchyard_state.version + 1""")) {
            upsert.setString(1, mode);
            upsert.setLong(2, System.currentTimeMillis());
            upsert.setString(3, recording ? "BLUE" : null);
            upsert.setString(4, recording ? epoch : null);
            upsert.setString(5, recording ? marker : null);
            if (recording && marker != null) {
                upsert.setLong(6, System.currentTimeMillis());
                upsert.setBoolean(7, true);
            } else {
                upsert.setNull(6, Types.BIGINT);
                upsert.setNull(7, Types.BOOLEAN);
            }
            upsert.executeUpdate();
        }
    }

    private static long lastMarker() throws SQLException {
        return Long.parseLong(value("SELECT coalesce(max(id), 0) FROM probe_marker"));
    }

    private static List<Marker> markersSince(long since, String key) throws SQLException {
        List<Marker> all = markers(key);
        long before = count("SELECT count(*) FROM probe_marker WHERE (owner = ? OR entity_id LIKE ?) AND id <= ?", key, "%" + key + "%", since);
        return all.subList((int) before, all.size());
    }

    private static HttpResponse<String> apply(SwitchyardPayload... items) {
        lastApplied = protectedBatch(STATE_EPOCH, null, List.of(items));
        return apply(node1, lastApplied);
    }

    // a batch of the source's outbox: every item carries its obligation and the batch's group, sealed for the epoch
    private static SwitchyardBatch protectedBatch(String epoch, List<String> obligationIds, List<SwitchyardPayload> items) {
        List<String> users = items.stream().map(SwitchyardPayload::userId).filter(Objects::nonNull).distinct().toList();
        List<String> sessions = items.stream().map(item -> switch (item) {
            case SessionSync sync -> sync.sessionId();
            case SessionLogout logout -> logout.sessionId();
            default -> null;
        }).filter(Objects::nonNull).distinct().toList();
        return Sealing.protectedBatch(secrets.encryptionKey(), ClusterName.BLUE, version, users, sessions, epoch, obligationIds, items);
    }

    // the staged receipts of T-417, which T-432 selects in production
    private static HttpResponse<String> apply(KeycloakNode node, SwitchyardBatch batch) {
        return SharedEnvironment.apply(node, "switchyard", secrets.switchyardSecret(), batch, System.currentTimeMillis() + 30_000);
    }

    private static SwitchyardBatch withEpoch(SwitchyardBatch batch, String epoch) {
        return new SwitchyardBatch(batch.schemaVersion(), batch.batchId(), batch.sourceCluster(), batch.sourceVersion(), batch.keyId(), batch.realm(),
                batch.createdAt(), batch.userIds(), batch.sessionIds(), batch.singleUseKeys(), batch.items(), batch.unguarded(), epoch,
                batch.attemptId());
    }

    private static SwitchyardBatch from(SwitchyardBatch batch, ClusterName source) {
        return new SwitchyardBatch(batch.schemaVersion(), batch.batchId(), source, batch.sourceVersion(), batch.keyId(), batch.realm(),
                batch.createdAt(), batch.userIds(), batch.sessionIds(), batch.singleUseKeys(), batch.items(), batch.unguarded(),
                batch.recordingEpoch(), batch.attemptId());
    }

    private static UserUpsert upsert(String userId, String username, String firstName, List<String> realmRoles) {
        return new UserUpsert(userId, username, username + "@example.org", true, firstName, "User", true, null, realmRoles, 0, null, Map.of(),
                List.of(), List.of(), List.of(), Map.of(), List.of(), List.of(), List.of(), List.of(), null, null);
    }

    private static SessionSync sync(String sid, String userId, String username, int started, int refreshed, Map<String, String> notes) {
        Map<String, String> clientNotes = Map.of("startedAt", Integer.toString(started), "userSessionStartedAt", Integer.toString(started));
        return new SessionSync(sid, userId, username, "127.0.0.1", "openid-connect", false, started, refreshed, "LOGGED_IN", notes,
                List.of(new ClientSessionSnapshot(CLIENT, null, null, started, refreshed, clientNotes)), null);
    }

    private static JsonNode observedSession(KeycloakNode node, String userId, String sid) {
        HttpResponse<String> response = node.admin().send("GET", "/" + REALM + "/users/" + userId + "/sessions", "");
        if (response.statusCode() != 200) {
            return null;
        }
        try {
            for (JsonNode session : MAPPER.readTree(response.body())) {
                if (session.path("id").asText().equals(sid)) {
                    return session;
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return null;
    }

    private static int now() {
        return (int) (System.currentTimeMillis() / 1000);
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
