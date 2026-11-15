// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.TIMEOUT;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * T-39 spike, removed by T-46: proves the facts the 003 plan marks "spike" on {@code BLUE} 26.6.4 and {@code GREEN}
 * 26.8.2, with the SPI's spike probe enabled ({@code switchyard.spike.probe}).
 * <p>
 * Only the Maven profile {@code spike} runs it. The results go to the test output and to {@code target/spike/}.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ProvidersLocksSpike {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final String SPI = "org.keycloak.switchyard.spi.";
    private static final String SINGLE_USE = "org.keycloak.models.SingleUseObjectProvider";
    private static final String REVOKED = "org.keycloak.models.RevokedTokenProvider";
    private static final String CLUSTER = "org.keycloak.cluster.ClusterProvider";
    private static final Pattern WRAPPER_WARNINGS = Pattern.compile("instead of 'switchyard'|provider to wrap");
    private static final long AT_ONCE_MILLIS = 500;
    private static final Duration LOCK_TIMEOUT = Duration.ofSeconds(10);
    private static final StringBuilder REPORT = new StringBuilder();

    private static SwitchyardEnvironment environment;
    private static KeycloakNode blue;
    private static KeycloakNode green;
    private static String clientSecret;

    @BeforeAll
    static void start() {
        environment = SwitchyardEnvironment.startForProbeSpike(Map.of("JAVA_OPTS_APPEND", "-Dswitchyard.spike.probe=true"));
        blue = environment.blueNode();
        environment.cloneBlueDatabase();
        green = environment.startGreen();
        clientSecret = environment.secrets().clientSecret();
        awaitNoBacklog();
    }

    @AfterAll
    static void stop() {
        try {
            System.out.println(REPORT);
            Path file = Path.of("target", "spike", "providers-locks-session-close.txt");
            Files.createDirectories(file.getParent());
            Files.writeString(file, REPORT.toString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            if (environment != null) {
                environment.close();
            }
        }
    }

    @Test
    @Order(1)
    void wrappersAreTheDefaultProviders() {
        JsonNode onBlue = providers(blue);
        report("D-39 providers on BLUE 26.6.4: " + onBlue);
        assertWrapped(onBlue.get(SINGLE_USE), "SwitchyardSingleUseObjectProvider", "infinispan");
        assertEquals("absent", onBlue.get(REVOKED).asText());
        assertWrapped(onBlue.get(CLUSTER), "SwitchyardClusterProvider", "infinispan");
        assertTrue(onBlue.get("singleUseObjects()").asText().endsWith("SwitchyardSingleUseObjectProvider"));

        JsonNode onGreen = providers(green);
        report("D-39 providers on GREEN 26.8.2: " + onGreen);
        assertWrapped(onGreen.get(SINGLE_USE), "SwitchyardSingleUseObjectProvider", "infinispan");
        assertWrapped(onGreen.get(REVOKED), "SwitchyardRevokedTokenProvider", "infinispan");
        assertWrapped(onGreen.get(CLUSTER), "SwitchyardClusterProvider", "infinispan");

        assertFalse(WRAPPER_WARNINGS.matcher(blue.logs()).find(), "a wrapper's WARN line on BLUE");
        assertFalse(WRAPPER_WARNINGS.matcher(green.logs()).find(), "a wrapper's WARN line on GREEN");
        report("D-39 internal SPI warnings on GREEN: " + green.logs().lines().filter(line -> line.contains("internal SPI")).toList());
    }

    @Test
    @Order(2)
    void nowaitLockFailsAtOnceAndDeleteWaitsForIt() {
        SharedEnvironment.TestUser user = SharedEnvironment.createUser(blue);
        String sid = sid(browser(blue).login(user.username(), user.password(), clientSecret));
        awaitNoBacklog();
        locks("BLUE 26.6.4", blue, environment::queryBlueDatabase, user.id(), sid);
        locks("GREEN 26.8.2", green, environment::queryGreenDatabase, user.id(), sid);
    }

    private void locks(String name, KeycloakNode node, UnaryOperator<String> sql, String userId, String sid) {
        assertEquals("1", sql.apply("SELECT count(*) FROM offline_user_session WHERE user_session_id = '" + sid + "'").trim(), "session row on " + name);

        CompletableFuture<JsonNode> held = CompletableFuture.supplyAsync(() -> lock(node, "users=" + userId + "&holdMillis=1000"));
        Await.until(LOCK_TIMEOUT, "the spike's user lock on " + name, () -> !renderedLocks(sql).isEmpty());
        report("D-38 JPQL user lock SQL on " + name + ": " + renderedLocks(sql));
        report("D-38 held user lock on " + name + ": " + held.join());

        for (String[] row : new String[][] {
                {"users=" + userId, "UPDATE user_entity SET first_name = first_name WHERE id = '" + userId + "'"},
                {"sessions=" + sid, "UPDATE offline_user_session SET last_session_refresh = last_session_refresh WHERE user_session_id = '" + sid + "'"}}) {
            CompletableFuture<String> writer = holdInDatabase(sql, row[1], 3);
            JsonNode attempt = lock(node, row[0]);
            report("D-38 NOWAIT attempt on " + name + " while another transaction writes (" + row[0].split("=")[0] + "): " + attempt);
            assertEquals("failed", attempt.get("outcome").asText(), name + " " + row[0]);
            assertTrue(attempt.get("lockMillis").asLong() < AT_ONCE_MILLIS, name + " " + row[0] + " " + attempt);
            writer.join();
            JsonNode control = lock(node, row[0]);
            assertEquals("locked", control.get("outcome").asText(), name + " " + row[0] + " " + control);
        }

        CompletableFuture<JsonNode> holding = CompletableFuture.supplyAsync(() -> lock(node, "sessions=" + sid + "&holdMillis=3000"));
        Await.until(LOCK_TIMEOUT, "the spike's session lock on " + name, () -> !renderedLocks(sql).isEmpty());
        report("D-38 JPQL session lock SQL on " + name + ": " + renderedLocks(sql));
        long start = System.nanoTime();
        sql.apply("DELETE FROM offline_client_session WHERE user_session_id = '" + sid + "'; DELETE FROM offline_user_session WHERE user_session_id = '" + sid + "'");
        long waited = Duration.ofNanos(System.nanoTime() - start).toMillis();
        JsonNode lock = holding.join();
        report("D-38 session-row delete on " + name + " waited " + waited + " ms for the held lock " + lock);
        assertEquals("locked", lock.get("outcome").asText());
        assertTrue(waited > 1500, "the delete on " + name + " waited only " + waited + " ms");
        assertEquals("0", sql.apply("SELECT count(*) FROM offline_user_session WHERE user_session_id = '" + sid + "'").trim());
    }

    @Test
    @Order(3)
    void greensApplyWaitsForARowLock() throws InterruptedException {
        SharedEnvironment.TestUser user = SharedEnvironment.createUser(blue);
        JsonNode tokens = browser(blue).login(user.username(), user.password(), clientSecret);
        String sid = sid(tokens);
        awaitNoBacklog();
        Thread.sleep(1100); // so the refresh changes the session's last refresh, which is in seconds

        long deliveredBefore = stats("delivered");
        long failedBefore = stats("failed");
        CompletableFuture<String> lock = holdInDatabase(environment::queryGreenDatabase,
                "SELECT 1 FROM offline_user_session WHERE user_session_id = '" + sid + "' FOR UPDATE", 3);
        long start = System.nanoTime();
        browser(blue).refresh(tokens.get("refresh_token").asText(), clientSecret);
        String[] waiting = new String[1];
        boolean[] inFlight = new boolean[1];
        Await.until(Duration.ofSeconds(3), "GREEN's apply waits for the row lock", () -> {
            String query = environment.queryGreenDatabase("SELECT query FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND datname = 'keycloak'").trim();
            if (!query.isEmpty()) {
                waiting[0] = query;
            }
            inFlight[0] |= stats("inFlight") > 0;
            return waiting[0] != null && inFlight[0];
        });
        long delivered = stats("delivered");
        lock.join();
        awaitNoBacklog();
        long millis = Duration.ofNanos(System.nanoTime() - start).toMillis();
        report("D-49 GREEN's apply waited on the row lock: query '" + waiting[0] + "', delivered while held " + (delivered - deliveredBefore)
                + ", drained " + millis + " ms after the refresh, delivered " + (stats("delivered") - deliveredBefore) + ", failed " + (stats("failed") - failedBefore));
        assertEquals(deliveredBefore, delivered, "a batch reached GREEN while the row was locked");
        assertTrue(stats("delivered") > deliveredBefore);
        assertEquals(failedBefore, stats("failed"));
    }

    @Test
    @Order(4)
    void listenerCloseSeesTheDetach() {
        assertAll(() -> detach("BLUE 26.6.4", blue, false), () -> detach("GREEN 26.8.2", green, false));
    }

    private void detach(String name, KeycloakNode node, boolean expectAttached) {
        node.admin().put(REALM_PATH, Map.of("revokeRefreshToken", true, "refreshTokenMaxReuse", 0));
        try {
            SharedEnvironment.TestUser user = SharedEnvironment.createUser(node);
            JsonNode tokens = browser(node).login(user.username(), user.password(), clientSecret);
            String sid = sid(tokens);
            String refreshToken = tokens.get("refresh_token").asText();
            browser(node).refresh(refreshToken, clientSecret);
            RuntimeException reuse = assertThrows(RuntimeException.class, () -> browser(node).refresh(refreshToken, clientSecret));
            report("D-44 reuse on " + name + ": " + reuse.getMessage());

            Pattern closeLine = Pattern.compile("SWITCHYARD-SPIKE D-44 close user session " + sid + " client (\\S+) attached=(\\w+) reason '([^']*)' thread (\\S+)");
            Await.until(Duration.ofSeconds(10), "the D-44 close line on " + name, () -> closeLine.matcher(node.logs()).find());
            Matcher close = closeLine.matcher(node.logs());
            assertTrue(close.find());
            Matcher event = Pattern.compile("SWITCHYARD-SPIKE D-44 event REFRESH_TOKEN_ERROR user session " + sid + " .* thread (\\S+)").matcher(node.logs());
            assertTrue(event.find());
            JsonNode session = SharedEnvironment.session(node, user.id(), sid);
            report("D-44 on " + name + ": close() sees attached=" + close.group(2) + ", reason '" + close.group(3) + "', event thread " + event.group(1)
                    + ", close thread " + close.group(4) + ", admin view of the session " + (session == null ? null : session.path("clients")));
            assertEquals("Maximum allowed refresh token reuse exceeded", close.group(3));
            assertEquals(String.valueOf(expectAttached), close.group(2), name);
            assertEquals(event.group(1), close.group(4), "the event and close() run on one thread on " + name);
            assertEquals(expectAttached, session != null && session.path("clients").size() > 0, name + " " + session);
        } finally {
            node.admin().put(REALM_PATH, Map.of("revokeRefreshToken", false, "refreshTokenMaxReuse", 0));
        }
    }

    @Test
    @Order(5)
    void statelessGreenStartsOnAClone() {
        awaitNoBacklog();
        environment.stopGreen();
        environment.cloneBlueDatabase();
        // Without a cluster name, 26.8.2 refuses to start: "cache-embedded-cluster-name: Required when feature 'stateless' is set
        // and embedded Infinispan is enabled" (first T-39 run), which contradicts SC-3's "no further options".
        green = environment.startStatelessGreen(Map.of("KC_CACHE_EMBEDDED_CLUSTER_NAME", "switchyard-green"));
        JsonNode providers = providers(green);
        report("SC-3 GREEN 26.8.2 with stateless and cache-embedded-cluster-name started on a clone of BLUE 26.6.4");
        report("D-39 providers on GREEN 26.8.2 with stateless: " + providers);
        assertWrapped(providers.get(SINGLE_USE), "SwitchyardSingleUseObjectProvider", "jpa");
        assertWrapped(providers.get(REVOKED), "SwitchyardRevokedTokenProvider", "jpa");
        assertFalse(WRAPPER_WARNINGS.matcher(green.logs()).find(), "a wrapper's WARN line on GREEN with stateless");
        assertNotNull(green.admin().get(REALM_PATH));
        assertWrapped(providers.get(CLUSTER), "SwitchyardClusterProvider", "infinispan-db");
    }

    private static void assertWrapped(JsonNode spi, String providerClass, String delegate) {
        assertEquals("switchyard", spi.get("default").asText(), spi.toString());
        assertEquals(SPI + (providerClass.contains("Cluster") ? "cluster." : "singleuse.") + providerClass, spi.get("provider").asText(), spi.toString());
        assertEquals(delegate, spi.get("delegate").asText(), spi.toString());
    }

    /** The SQL of the spike's open lock transactions, as PostgreSQL shows it. */
    private static String renderedLocks(UnaryOperator<String> sql) {
        return sql.apply("SELECT query FROM pg_stat_activity WHERE state = 'idle in transaction' AND query ILIKE '%nowait%'").trim();
    }

    /** Runs a statement in a transaction that stays open for the given seconds; returns once the transaction is open. */
    private static CompletableFuture<String> holdInDatabase(UnaryOperator<String> sql, String statement, int seconds) {
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        CompletableFuture<String> done = CompletableFuture.supplyAsync(
                () -> sql.apply("BEGIN; " + statement + "; SELECT pg_sleep(" + seconds + "); COMMIT;"), executor);
        done.whenComplete((result, error) -> executor.shutdown());
        Await.until(TIMEOUT, "the open transaction", () ->
                !sql.apply("SELECT pid FROM pg_stat_activity WHERE query LIKE '%pg_sleep(" + seconds + ")%' AND state = 'active' AND pid <> pg_backend_pid()").isBlank());
        return done;
    }

    private static JsonNode providers(KeycloakNode node) {
        return send(node, HttpRequest.newBuilder(spike(node, "providers")).GET());
    }

    private static JsonNode lock(KeycloakNode node, String query) {
        return send(node, HttpRequest.newBuilder(spike(node, "lock?" + query)).POST(HttpRequest.BodyPublishers.noBody()));
    }

    private static URI spike(KeycloakNode node, String path) {
        return URI.create(node.baseUrl() + "/realms/" + SwitchyardEnvironment.REALM + "/switchyard-spike/" + path);
    }

    private static JsonNode send(KeycloakNode node, HttpRequest.Builder request) {
        try {
            HttpResponse<String> response = HTTP.send(request.timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException(node.name() + " returned " + response.statusCode() + ": " + response.body());
            }
            return JSON.readTree(response.body());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static String sid(JsonNode tokens) {
        return Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
    }

    private static Browser browser(KeycloakNode node) {
        return new Browser(environment.publicUrl(), node.baseUrl());
    }

    private static long stats(String field) {
        return environment.proxy().status().get("targets").get("GREEN").get(field).asLong();
    }

    private static void report(String line) {
        synchronized (REPORT) {
            REPORT.append(line).append('\n');
        }
    }

    private static void awaitNoBacklog() {
        Await.until(TIMEOUT, "no pending or in-flight batches", () -> {
            JsonNode targets = environment.proxy().status().get("targets");
            for (String target : new String[] {"BLUE", "GREEN"}) {
                JsonNode stats = targets.get(target);
                if (!stats.get("ready").asBoolean() || stats.get("pending").asLong() != 0 || stats.get("inFlight").asLong() != 0) {
                    return false;
                }
            }
            return true;
        });
    }
}
