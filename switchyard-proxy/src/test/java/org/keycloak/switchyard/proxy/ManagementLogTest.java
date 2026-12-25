// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.proxy.TestBodies.BODY;
import static org.keycloak.switchyard.proxy.TestBodies.NONCE;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.proxy.common.ClusterVersions;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.routing.RoutingDecisions;
import org.keycloak.switchyard.proxy.state.ProxyMembership;
import org.keycloak.switchyard.proxy.state.StateStore;

/**
 * The audit lines of the management interface name the caller and the change (R-LOG-1), failed authentication logs at most once a minute per address (R-LOG-2),
 * and the line about a refused batch quotes the extension's version (R-LOG-7).
 */
@QuarkusTest
@TestProfile(ManagementLogTest.Profile.class)
class ManagementLogTest {

    private static final int BLUE_PORT = 19097;
    private static final int GREEN_PORT = 19098;
    private static final String SECRET = "Bearer test-secret-at-least-32-bytes-long";

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("switchyard.initial-mode", "BLUE",
                    "switchyard.clusters.blue.url", "http://localhost:" + BLUE_PORT,
                    "switchyard.clusters.green.url", "http://localhost:" + GREEN_PORT,
                    "switchyard.readiness.interval", "20ms");
        }
    }

    private static volatile boolean greenReady;
    private static Vertx vertx;

    @BeforeAll
    static void startStubs() throws Exception {
        vertx = Vertx.vertx();
        for (var entry : Map.of(BLUE_PORT, ClusterName.BLUE, GREEN_PORT, ClusterName.GREEN).entrySet()) {
            var decisions = new FakeDecisions(decision -> {
            }).store(FakeDecisions.seed(ClusterName.BLUE, CaptureState.RECORDING));
            var cut = new FakeCut();
            vertx.createHttpServer().requestHandler(request -> {
                if (cut.handle(request)) {
                    return;
                }
                if (request.path().startsWith(FakeDecisions.PATH) && !(entry.getValue() == ClusterName.GREEN && !greenReady)) {
                    request.body().onSuccess(body -> decisions.handle(request, body));
                    return;
                }
                if (entry.getValue() == ClusterName.GREEN && !greenReady || !request.path().equals("/realms/master/switchyard/capture")) {
                    request.response().setStatusCode(503).end();
                    return;
                }
                request.body().onSuccess(body -> request.response().putHeader("Content-Type", "application/json").end(
                        "{\"cluster\":\"" + entry.getValue() + "\",\"record\":{\"state\":\"RECORDING\",\"storedAt\":1},"
                                + "\"stored\":true,\"ageMillis\":5,\"refreshIntervalMillis\":60000}"));
            }).listen(entry.getKey()).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @AfterAll
    static void stopStubs() throws Exception {
        greenReady = false;
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @ConfigProperty(name = "quarkus.http.test-port")
    int controllerPort;

    @Inject
    ReadinessMonitor readiness;

    @Inject
    RoutingDecisions decisions;

    @Inject
    SwitchyardEventStore store;

    @Inject
    StateStore modes;

    @Inject
    ObjectMapper mapper;

    @Inject
    ClusterVersions versions;

    @Inject
    ProxyMembership membership;

    @ConfigProperty(name = "quarkus.application.version")
    String proxyVersion;

    private final HttpClient http = HttpClient.newHttpClient();
    private final List<String> lines = new CopyOnWriteArrayList<>();
    private final java.util.logging.Logger logger = java.util.logging.Logger.getLogger(ManagementRoutes.class.getName());
    private final Handler handler = new Handler() {
        @Override
        public void publish(LogRecord record) {
            lines.add(record.getLevel() + " " + new java.util.logging.SimpleFormatter().formatMessage(record));
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    @BeforeEach
    void capture() {
        logger.setLevel(Level.INFO);
        logger.addHandler(handler);
    }

    @AfterEach
    void release() {
        logger.removeHandler(handler);
    }

    private HttpResponse<String> post(String path, String body, String authorization) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + controllerPort + path)).POST(HttpRequest.BodyPublishers.ofString(body));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> cutover(String mode) throws Exception {
        return post("/q/switchyard/cutover", "{\"mode\":\"" + mode + "\"}", SECRET);
    }

    private void awaitReady(boolean green) {
        greenReady = green;
        await("the readiness to settle").pollInterval(Duration.ofMillis(10))
                .until(() -> readiness.isReady(ClusterName.GREEN) == green && readiness.isReady(ClusterName.BLUE));
    }

    private List<String> matching(String text) {
        return lines.stream().filter(l -> l.contains(text)).toList();
    }

    private static void assertSingle(List<String> found, String expected) {
        assertEquals(1, found.size(), found.toString());
        assertTrue(found.get(0).contains(expected), found.get(0));
    }

    @Test
    void logsACutoverAndARefusedCutover() throws Exception {
        assertTrue(modes.compareAndSet(modes.current().mode(), Mode.BLUE, "test"));
        awaitReady(true);
        assertEquals(409, cutover("BLUE").statusCode());
        var refused = matching("Cutover by");
        assertSingle(refused, "WARN Cutover by 127.0.0.1 refused: BLUE -> BLUE: transition BLUE -> BLUE is not allowed");

        lines.clear();
        await("the cutover to succeed").pollInterval(Duration.ofMillis(50)).until(() -> cutover("GREEN").statusCode() == 200);
        assertEquals(200, cutover("BLUE").statusCode());
        var done = matching("INFO Cutover by");
        assertEquals(2, done.size(), lines.toString());
        assertTrue(done.get(0).contains("INFO Cutover by 127.0.0.1: BLUE -> DRAINING_TO_GREEN, the drain ends at "), done.get(0));
        assertTrue(done.get(1).contains("INFO Cutover by 127.0.0.1: DRAINING_TO_GREEN -> BLUE"), done.get(1));
        assertFalse(lines.toString().contains("test-secret"));
    }

    @Test
    void logsEachCutoverWithTheDeprecatedQueryParameters() throws Exception {
        assertTrue(modes.compareAndSet(modes.current().mode(), Mode.BLUE, "test"));
        awaitReady(true);
        lines.clear();
        for (int i = 0; i < 2; i++) {
            assertEquals(409, post("/q/switchyard/cutover?mode=BLUE&drain=0s", "", SECRET).statusCode());
        }
        var warnings = matching("deprecated");
        assertEquals(2, warnings.size(), lines.toString());
        assertTrue(warnings.get(0).contains("WARN Cutover by 127.0.0.1 uses the query parameters of /q/switchyard/cutover, which are deprecated and removed in 1.0; "
                + "send the JSON body {\"mode\":\"BLUE\",\"drain\":\"0s\"} instead"), warnings.get(0));
    }

    @Test
    void logsSleepAndWake() throws Exception {
        assertTrue(modes.compareAndSet(modes.current().mode(), Mode.BLUE, "test"));
        assertEquals(200, post("/q/switchyard/capture", "{\"state\":\"SLEEPING\"}", SECRET).statusCode(), "the serving cluster holds the sleeping decision");
        assertEquals(200, post("/q/switchyard/capture", "{\"state\":\"RECORDING\"}", SECRET).statusCode());
        var changes = matching("Capture change by");
        assertEquals(2, changes.size(), lines.toString());
        assertTrue(changes.get(0).startsWith("INFO Capture change by 127.0.0.1: "), changes.get(0));
        assertTrue(changes.get(0).endsWith(" -> SLEEPING"), changes.get(0));
        assertEquals("INFO Capture change by 127.0.0.1: SLEEPING -> RECORDING", changes.get(1));

        assertTrue(modes.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test"));
        try {
            lines.clear();
            assertEquals(409, post("/q/switchyard/capture", "{\"state\":\"SLEEPING\"}", SECRET).statusCode());
            assertSingle(matching("Capture change by"), "WARN Capture change by 127.0.0.1 refused: RECORDING -> SLEEPING: the capture state cannot be changed");
        } finally {
            assertTrue(modes.compareAndSet(Mode.DRAINING_TO_GREEN, Mode.BLUE, "test"));
        }
    }

    // R-PRX-119, R-PRX-126
    @Test
    void aFenceThroughTheEndpointLetsAStartBlockedByASilentProxyFinish() throws Exception {
        assertTrue(modes.compareAndSet(modes.current().mode(), Mode.BLUE, "test"));
        modes.setCapture(CaptureState.SLEEPING, "test");
        assertNull(modes.current().controller().pendingCapture());

        long counter = membership.issueCounter("silent-pod", "a", 0).value();
        assertTrue(membership.register("silent-pod", "a", counter).ok());
        assertEquals(202, post("/q/switchyard/capture", "{\"state\":\"RECORDING\"}", SECRET).statusCode(), "the silent proxy blocks the start");
        await("the start remains pending").during(Duration.ofMillis(1200)).atMost(Duration.ofSeconds(3))
                .until(() -> modes.current().controller().pendingCapture() != null);

        var fence = post("/q/switchyard/proxies/fence", "{\"instanceId\":\"silent-pod\",\"incarnationId\":\"a\",\"registrationCounter\":" + counter
                + ",\"externallyFenced\":true}", SECRET);
        assertEquals(200, fence.statusCode(), fence.body());
        await("the start completes after fencing").atMost(Duration.ofSeconds(10))
                .until(() -> modes.current().controller().pendingCapture() == null && modes.current().capture() == CaptureState.RECORDING);
    }

    @Test
    void logsAPurgeAndARefusedPurge() throws Exception {
        assertTrue(modes.compareAndSet(modes.current().mode(), Mode.BLUE, "test"));
        awaitReady(true);
        assertEquals(409, post("/q/switchyard/queue/purge", "{\"target\":\"GREEN\"}", SECRET).statusCode());
        assertSingle(matching("Purge by"), "WARN Purge by 127.0.0.1 refused: target GREEN: cluster GREEN is ready");

        awaitReadyKeepingBlue();
        lines.clear();
        assertEquals(200, post("/q/switchyard/queue/purge", "{\"target\":\"GREEN\"}", SECRET).statusCode());
        assertSingle(matching("Purge by"), "INFO Purge by 127.0.0.1: target GREEN, ");
        assertTrue(matching("Purge by").get(0).contains(" batches dropped"));
        assertTrue(matching("Purge by").get(0).endsWith(" parked keys dropped, 0 failed batches cleared"), matching("Purge by").get(0));
    }

    private void awaitReadyKeepingBlue() {
        greenReady = false;
        await("GREEN to stop being ready").pollInterval(Duration.ofMillis(10)).until(() -> !readiness.isReady(ClusterName.GREEN));
    }

    @Test
    void warnsOncePerMinuteAboutFailedAuthentication() throws Exception {
        assertEquals(401, post("/q/switchyard/cutover", "{\"mode\":\"BLUE\"}", null).statusCode());
        assertEquals(401, post("/q/switchyard/events", "{}", "Bearer wrong").statusCode());
        var warnings = matching("failed authentication");
        assertSingle(warnings, "WARN Management request from 127.0.0.1 failed authentication");
        assertFalse(warnings.get(0).contains("wrong"));
    }

    @Test
    void quotesTheVersionOfARefusedBatch() throws Exception {
        var batch = new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "0123456789abcdef", "log-realm", 1L,
                List.of("log-user"), List.of("log-session"), null, List.of(SwitchyardItem.of(new SessionLogout("log-session", "log-user"), NONCE, BODY, null, null)), null, null, TestIngest.epoch(decisions), null);
        var request = TestIngest.admitted(HttpRequest.newBuilder(URI.create("http://localhost:" + controllerPort + "/q/switchyard/events")), store, ClusterName.BLUE)
                .header("Authorization", SECRET).header("Content-Type", "application/json").header("Switchyard-Version", "0.0.1\" FORGED\tTAB")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(batch)));
        try {
            assertEquals(409, http.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            assertSingle(matching("Batch from"), "WARN Batch from BLUE refused: the extension of BLUE runs Switchyard \"0.0.1\\\" FORGED\\u0009TAB\", the proxy " + proxyVersion);
        } finally {
            versions.record(ClusterName.BLUE, Map.of("Switchyard-Version", proxyVersion)::get);
        }
    }
}
