// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
 * The staged direct delivery of 031 (T-419, R-SPI-118, R-TST-49) in a real Keycloak: the probe in {@code switchyard-e2e-providers} records
 * a writer's work through the staged capture and delivers it with {@code DirectDelivery} on parallel workers to a receiver in the same node,
 * which the test holds and releases. Each case logs its observations as {@code EVIDENCE} lines for the plan.
 * <p>
 * Only the Maven profile {@code extended} runs it; {@code -Dkeycloak.blue.version} selects the version under test.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DirectDeliveryIT {

    private static final Logger LOG = LoggerFactory.getLogger(DirectDeliveryIT.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String REALM = SwitchyardEnvironment.REALM;
    private static final String DATABASE = "keycloak";
    private static final String PEER = "http://localhost:8080/realms/" + REALM + "/switchyard-probe-peer/apply";
    /** Longer than any case, so only a commit's signal starts delivery unless a case asks for the periodic scan. */
    private static final int NO_TICK = 600_000;
    private static final Duration WAIT = Duration.ofSeconds(60);
    private static final String LOGIN_PASSWORD = "load-password-" + UUID.randomUUID();

    private static final Network NETWORK = Network.newNetwork();
    private static final List<GenericContainer<?>> CONTAINERS = new ArrayList<>();
    private static Secrets secrets;
    private static PostgreSQLContainer database;
    private static KeycloakNode node;
    private static String epoch;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(() -> CONTAINERS.stream()
            .filter(GenericContainer::isRunning)
            .map(container -> "=== " + container.getNetworkAliases() + "\n" + container.getLogs())
            .collect(Collectors.joining("\n")));

    @BeforeAll
    static void start() throws Exception {
        E2eSettings settings = E2eSettings.load();
        String version = settings.blueVersion();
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
                        .env("PROBE_NODE", "build")
                        .run("/opt/keycloak/bin/kc.sh build --db=postgres --health-enabled=true --metrics-enabled=true"));
        GenericContainer<?> keycloak = new GenericContainer<>(image)
                .withNetwork(NETWORK)
                .withNetworkAliases("node1")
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
                .withEnv("PROBE_NODE", "node1")
                // the staged delivery sends to the probe's receiver; the extension's own capture stays asleep
                .withEnv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__CLUSTER", "GREEN")
                .withEnv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__CONTROLLER_URL", "http://controller.invalid:9000")
                .withEnv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__PEER_URL", "http://peer.invalid:8080")
                .withEnv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__SECRET", secrets.switchyardSecret())
                .withEnv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__ENCRYPTION_KEY", secrets.encryptionKey())
                .withCommand("start", "--optimized")
                .withExposedPorts(8080, 9000)
                .withLogConsumer(new Slf4jLogConsumer(LoggerFactory.getLogger("keycloak-node1")))
                .waitingFor(Wait.forHttp("/health/ready").forPort(9000).withStartupTimeout(Duration.ofMinutes(5)));
        CONTAINERS.add(keycloak);
        keycloak.start();
        node = new KeycloakNode("node1", keycloak, secrets.adminClientSecret());
        node.admin().post("", Map.of("realm", REALM, "enabled", true));
        epoch = UUID.randomUUID().toString();
        assertEquals(204, probe("POST", "capture", MAPPER.writeValueAsString(Map.of("epoch", epoch, "route", "DIRECT"))).statusCode());
        LOG.info("EVIDENCE version={}", version);
    }

    @AfterAll
    static void stop() {
        for (int i = CONTAINERS.size() - 1; i >= 0; i--) {
            CONTAINERS.get(i).stop();
        }
        NETWORK.close();
    }

    @AfterEach
    void release() throws Exception {
        peer(false, 0);
        probe("DELETE", "delivery", null);
    }

    @Test
    @Order(1)
    void aHeldPeerBlocksNeitherTheRequestNorItsCommittedObligation() throws Exception {
        String user = createUser("held");
        peer(true, 0);
        deliver(4, NO_TICK, 30_000);
        long before = System.nanoTime();
        assertEquals(200, write(user, "a").statusCode());
        long first = millisSince(before);
        assertTrue(pending() >= 1, "the obligation committed with the request");
        await("the signal starts the send, as the periodic scan is off", () -> held().contains(List.of(user)));
        before = System.nanoTime();
        assertEquals(200, write(user, "b").statusCode());
        long second = millisSince(before);
        assertTrue(second < 5_000, "a write never waits for the held send: " + second + " ms");
        assertEquals(List.of(List.of(user)), held(), "the second write waits in the store behind its owner's send");
        peer(false, 0);
        await("both writes delivered", () -> pending() == 0);
        LOG.info("EVIDENCE held-peer firstWriteMillis={} secondWriteMillis={} arrivals={}", first, second, peerState().get("arrivals"));
    }

    @Test
    @Order(2)
    void independentGroupsRunInParallelUpToTheLimitAndAFreedSlotRefillsWhileTheFirstIsHeld() throws Exception {
        List<String> users = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            users.add(createUser("parallel-" + i));
        }
        peer(true, 0);
        deliver(4, NO_TICK, 30_000);
        for (String user : users) {
            assertEquals(200, write(user, "p").statusCode());
        }
        await("four sends held at once", () -> held().size() == 4);
        Thread.sleep(1_000);
        List<List<String>> held = held();
        assertEquals(4, held.size(), "no more sends than slots: " + held);
        assertEquals(4, held.stream().flatMap(List::stream).distinct().count(), "each held send covers one independent user");
        List<String> first = held.getFirst();
        List<String> second = held.get(1);
        assertTrue(release(second.getFirst()));
        await("the freed slot refills while the first send is still held", () -> {
            List<List<String>> now = held();
            return now.size() == 4 && now.contains(first) && !now.contains(second);
        });
        JsonNode counters = counters();
        assertEquals(4, counters.get("peak").asInt(), "the delivery never ran more attempts than slots");
        assertEquals(4, ((Number) peerState().get("peak")).intValue(), "the peer never saw more sends at once than slots");
        peer(false, 0);
        await("every group delivered", () -> pending() == 0);
        LOG.info("EVIDENCE parallel held={} refilled arrivals={}", held, peerState().get("arrivals"));
    }

    @Test
    @Order(3)
    void aRestartedDeliveryFindsWorkWithoutItsSignal() throws Exception {
        String user = createUser("restart");
        assertEquals(200, write(user, "r").statusCode());
        Thread.sleep(1_000);
        long waiting = pending();
        assertTrue(waiting > 0, "nothing delivers without a running delivery");
        deliver(4, 1_000, 30_000);
        await("the periodic scan delivers the work whose signal was lost", () -> pending() == 0);
        LOG.info("EVIDENCE restart waiting={} arrivals={}", waiting, peerState().get("arrivals"));
    }

    @Test
    @Order(4)
    void shutdownWithEverySlotBusyReturnsAndTheFencedWorkIsDeliveredLater() throws Exception {
        List<String> users = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            users.add(createUser("shutdown-" + i));
        }
        peer(true, 0);
        deliver(4, NO_TICK, 5_000);
        for (String user : users) {
            assertEquals(200, write(user, "s").statusCode());
        }
        await("every slot busy", () -> held().size() == 4);
        long waiting = pending();
        long before = System.nanoTime();
        assertEquals(204, probe("DELETE", "delivery", null).statusCode());
        long shutdown = millisSince(before);
        assertTrue(shutdown < 20_000, "closing waits a bounded time for the active attempts: " + shutdown + " ms");
        assertEquals(waiting, pending(), "the interrupted attempts keep their groups");
        peer(false, 0);
        deliver(4, 1_000, 5_000);
        await("the fenced groups are delivered once their fences pass", () -> pending() == 0);
        LOG.info("EVIDENCE shutdown closeMillis={} waiting={} arrivals={}", shutdown, waiting, peerState().get("arrivals"));
    }

    /**
     * D-362: no delivery, then one, two and four slots under the same paced writes and a peer that takes 100 ms per send, with password logins
     * alongside for their latency and the database pool's waits (T-436).
     */
    @Test
    @Order(5)
    void slotsCompareUnderSustainedWritesAndASlowPeer() throws Exception {
        List<String> users = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            users.add(node.admin().create("/" + REALM + "/users", Map.of("username", "load-" + i, "enabled", true, "firstName", "Load", "lastName",
                    "User", "email", "load-" + i + "@example.org", "credentials", List.of(Map.of("type", "password", "value", LOGIN_PASSWORD,
                            "temporary", false)))));
        }
        node.admin().post("/" + REALM + "/clients", Map.of("clientId", "load", "publicClient", true, "directAccessGrantsEnabled", true));
        for (int slots : List.of(0, 1, 2, 4)) {
            peer(false, 100);
            if (slots > 0) {
                deliver(slots, 1_000, 30_000);
            }
            String token = node.admin().token();
            List<Long> latencies = Collections.synchronizedList(new ArrayList<>());
            List<Long> logins = Collections.synchronizedList(new ArrayList<>());
            Map<String, Double> poolBefore = pool();
            long maxBacklog = 0;
            ExecutorService writers = Executors.newFixedThreadPool(12);
            try {
                long start = System.nanoTime();
                List<Future<?>> writes = new ArrayList<>();
                // 5 logins per second alongside the writes
                for (int i = 0; i < 50; i++) {
                    String username = "load-" + (i % users.size());
                    long at = start + TimeUnit.MILLISECONDS.toNanos(i * 200L + 25);
                    writes.add(writers.submit(() -> {
                        long wait = at - System.nanoTime();
                        if (wait > 0) {
                            TimeUnit.NANOSECONDS.sleep(wait);
                        }
                        long sent = System.nanoTime();
                        HttpResponse<String> response = login(username);
                        assertEquals(200, response.statusCode(), response.body());
                        logins.add(millisSince(sent));
                        return null;
                    }));
                }
                // 20 writes per second for 10 seconds, round robin over the users
                for (int i = 0; i < 200; i++) {
                    String user = users.get(i % users.size());
                    long at = start + TimeUnit.MILLISECONDS.toNanos(i * 50L);
                    writes.add(writers.submit(() -> {
                        long wait = at - System.nanoTime();
                        if (wait > 0) {
                            TimeUnit.NANOSECONDS.sleep(wait);
                        }
                        long sent = System.nanoTime();
                        HttpResponse<String> response = write(token, user, "load");
                        assertEquals(200, response.statusCode(), response.body());
                        latencies.add(millisSince(sent));
                        return null;
                    }));
                }
                while (writes.stream().anyMatch(write -> !write.isDone())) {
                    maxBacklog = Math.max(maxBacklog, pending());
                    Thread.sleep(250);
                }
                for (Future<?> write : writes) {
                    write.get();
                }
                long backlog = pending();
                Map<String, Double> poolAfter = pool();
                List<Long> sorted = latencies.stream().sorted().toList();
                List<Long> sortedLogins = logins.stream().sorted().toList();
                String loginsAndPool = "loginP50Millis=" + sortedLogins.get(sortedLogins.size() / 2) + " loginP99Millis="
                        + sortedLogins.get(sortedLogins.size() * 99 / 100) + " loginMaxMillis=" + sortedLogins.getLast() + " poolAcquired="
                        + delta(poolBefore, poolAfter, "agroal_acquire_count_total") + " poolBlockedMillis="
                        + delta(poolBefore, poolAfter, "agroal_blocking_time_total_milliseconds") + " poolBlockedMaxMillis="
                        + poolAfter.getOrDefault("agroal_blocking_time_max_milliseconds", -1.0);
                if (slots == 0) {
                    LOG.info("EVIDENCE slots=0 writes={} writeP50Millis={} writeP95Millis={} writeMaxMillis={} backlogAtEnd={} {}", sorted.size(),
                            sorted.get(sorted.size() / 2), sorted.get(sorted.size() * 95 / 100), sorted.getLast(), backlog, loginsAndPool);
                    deliver(4, 1_000, 30_000);
                    peer(false, 0);
                    await("the undelivered backlog drains", () -> pending() == 0);
                    probe("DELETE", "delivery", null);
                    continue;
                }
                long drainStart = System.nanoTime();
                await("the backlog drains", () -> pending() == 0);
                long drain = millisSince(drainStart);
                JsonNode counters = counters();
                assertTrue(counters.get("peak").asInt() <= slots);
                assertTrue(((Number) peerState().get("peak")).intValue() <= slots);
                LOG.info("EVIDENCE slots={} writes={} writeP50Millis={} writeP95Millis={} writeMaxMillis={} maxBacklog={} backlogAtEnd={}"
                        + " drainMillis={} attempts={} peakActive={} peerPeak={} {}", slots, sorted.size(), sorted.get(sorted.size() / 2),
                        sorted.get(sorted.size() * 95 / 100), sorted.getLast(), maxBacklog, backlog, drain, counters.get("attempted").asInt(),
                        counters.get("peak").asInt(), peerState().get("peak"), loginsAndPool);
            } finally {
                writers.shutdownNow();
            }
            probe("DELETE", "delivery", null);
        }
    }

    private HttpResponse<String> login(String username) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(node.baseUrl() + "/realms/" + REALM + "/protocol/openid-connect/token"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString("grant_type=password&client_id=load&scope=openid&username=" + username + "&password="
                        + LOGIN_PASSWORD))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    // the Agroal pool's counters from the management interface's metrics, summed over their labels
    private Map<String, Double> pool() throws Exception {
        String metrics = http.send(HttpRequest.newBuilder(URI.create(node.managementUrl() + "/metrics")).timeout(Duration.ofSeconds(10)).build(),
                HttpResponse.BodyHandlers.ofString()).body();
        Map<String, Double> values = new java.util.TreeMap<>();
        for (String line : metrics.split("\n")) {
            if (line.startsWith("agroal_")) {
                String name = line.contains("{") ? line.substring(0, line.indexOf('{')) : line.substring(0, line.indexOf(' '));
                values.merge(name, Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1)), Double::sum);
            }
        }
        return values;
    }

    private static long delta(Map<String, Double> before, Map<String, Double> after, String name) {
        return after.containsKey(name) ? Math.round(after.get(name) - before.getOrDefault(name, 0.0)) : -1;
    }

    private static void deliver(int slots, int tickMillis, int sendMillis) throws Exception {
        HttpResponse<String> response = probe("POST", "delivery",
                MAPPER.writeValueAsString(Map.of("peerUrl", PEER, "slots", slots, "tickMillis", tickMillis, "sendMillis", sendMillis)));
        assertEquals(204, response.statusCode(), response.body());
    }

    private static void peer(boolean hold, long delayMillis) throws Exception {
        HttpResponse<String> response = probe("POST", "peer", MAPPER.writeValueAsString(Map.of("hold", hold, "delayMillis", delayMillis)));
        assertEquals(204, response.statusCode(), response.body());
    }

    private static boolean release(String user) throws Exception {
        return MAPPER.readTree(probe("POST", "peer/release/" + user, null).body()).get("released").asBoolean();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> peerState() throws Exception {
        return MAPPER.readValue(probe("GET", "peer", null).body(), Map.class);
    }

    @SuppressWarnings("unchecked")
    private static List<List<String>> held() throws Exception {
        return (List<List<String>>) peerState().get("held");
    }

    private static JsonNode counters() throws Exception {
        return MAPPER.readTree(probe("GET", "delivery", null).body());
    }

    private static long pending() throws SQLException {
        try (Connection connection = DriverManager.getConnection(database.getJdbcUrl(), DATABASE, secrets.databasePassword());
                PreparedStatement select = connection.prepareStatement("SELECT count(*) FROM switchyard_dispatch WHERE epoch = ?")) {
            select.setString(1, epoch);
            try (ResultSet result = select.executeQuery()) {
                result.next();
                return result.getLong(1);
            }
        }
    }

    private static void await(String what, Check check) throws Exception {
        long end = System.nanoTime() + WAIT.toNanos();
        while (!check.holds()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("timed out waiting until " + what + "; peer " + peerState() + ", pending " + pending());
            }
            Thread.sleep(50);
        }
    }

    @FunctionalInterface
    private interface Check {
        boolean holds() throws Exception;
    }

    private static long millisSince(long nanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - nanos);
    }

    private static String createUser(String username) {
        return node.admin().create("/" + REALM + "/users", Map.of("username", username, "enabled", true));
    }

    private static HttpResponse<String> probe(String method, String path, String json) {
        return node.admin().send(method, "/" + REALM + "/switchyard-probe/" + path, json == null ? "" : json);
    }

    private static HttpResponse<String> write(String user, String value) throws Exception {
        return probe("POST", "users/" + user + "/write", MAPPER.writeValueAsString(Map.of("attribute", value)));
    }

    private HttpResponse<String> write(String token, String user, String value) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(node.baseUrl() + "/admin/realms/" + REALM + "/switchyard-probe/users/" + user + "/write"))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(Map.of("attribute", value + "-" + UUID.randomUUID()))))
                .build(), HttpResponse.BodyHandlers.ofString());
    }
}
