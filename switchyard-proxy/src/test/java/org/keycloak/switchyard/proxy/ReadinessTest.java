// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;

/** A cluster is ready exactly while its capture report answers 200 with a report (R-DLV-1, R-DLV-11). */
class ReadinessTest {

    private static final String REPORT = "{\"cluster\":\"GREEN\",\"record\":{\"state\":\"SLEEPING\",\"storedAt\":1},"
            + "\"stored\":true,\"ageMillis\":5,\"refreshIntervalMillis\":60000}";

    private static Vertx vertx;

    private HttpServer stub;
    private volatile int status = 200;
    private volatile boolean hang;
    private volatile String body = REPORT;
    private final List<String> authorizations = new CopyOnWriteArrayList<>();
    private ReadinessMonitor readiness;
    private ClusterVersions versions;
    private CaptureMonitor monitor;

    @BeforeAll
    static void startVertx() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void stopVertx() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @BeforeEach
    void setUp() throws Exception {
        stub = vertx.createHttpServer().requestHandler(request -> {
            authorizations.add(request.getHeader("Authorization"));
            if (hang) {
                return;
            }
            request.response().setStatusCode(status).putHeader("Content-Type", "application/json")
                    .putHeader("Switchyard-Keycloak-Version", "26.8.0").putHeader("Switchyard-Version", "1.2.3").end(status == 200 ? body : "");
        }).listen(0).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        readiness = new ReadinessMonitor();
        versions = new ClusterVersions();
        monitor = new CaptureMonitor(vertx, config(Map.of()), new InMemoryStateStore(Mode.BLUE, Clock.systemUTC()), readiness, new ObjectMapper(),
                versions);
    }

    @AfterEach
    void tearDown() throws Exception {
        monitor.close();
        stub.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private SwitchyardConfig config(Map<String, String> extra) {
        Map<String, String> properties = new HashMap<>(ConfigTest.REQUIRED);
        properties.put("switchyard.clusters.green.url", "http://localhost:" + stub.actualPort());
        properties.put("switchyard.readiness.interval", "10ms");
        properties.put("switchyard.readiness.timeout", "100ms");
        properties.putAll(extra);
        return ConfigTest.map(properties);
    }

    private String problem(ClusterName cluster) {
        return monitor.observed(cluster).problem();
    }

    private static void await(String what, BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, what);
            Thread.sleep(5);
        }
    }

    @Test
    void isReadyOnlyWhileTheCaptureReportAnswers200() throws Exception {
        assertFalse(readiness.isReady(ClusterName.GREEN));
        List<ClusterName> turnedReady = new CopyOnWriteArrayList<>();
        readiness.onReady(turnedReady::add);
        monitor.start();
        await("ready on a 200 report", () -> readiness.isReady(ClusterName.GREEN));
        // the listeners run just after readiness changes, so wait for them too
        await("the ready listener", () -> !turnedReady.isEmpty());
        assertEquals(List.of(ClusterName.GREEN), turnedReady);
        assertEquals("26.8.0", versions.keycloak(ClusterName.GREEN), "the version comes with the capture answer, before any batch");
        assertEquals("1.2.3", versions.switchyard(ClusterName.GREEN), "and so does the extension's");
        assertEquals("Bearer s3cret-s3cret-s3cret-s3cret-s3cret", authorizations.get(0));
        assertFalse(readiness.isReady(ClusterName.BLUE), "BLUE does not answer");
        await("BLUE's problem", () -> String.valueOf(problem(ClusterName.BLUE)).contains("does not answer at "));
        assertTrue(problem(ClusterName.BLUE).contains("check that it runs"), problem(ClusterName.BLUE));
        assertEquals(null, problem(ClusterName.GREEN));

        status = 401;
        await("not ready on 401", () -> !readiness.isReady(ClusterName.GREEN));
        // the monitor updates readiness just before the problem, so wait for the problem too
        await("the cause of a 401", () -> String.valueOf(problem(ClusterName.GREEN)).contains("answers HTTP 401; the extension on the cluster has another secret"));
        status = 404;
        await("the cause of a 404", () -> String.valueOf(problem(ClusterName.GREEN)).contains("without the Switchyard extension"));
        status = 200;
        await("ready again", () -> readiness.isReady(ClusterName.GREEN));
        status = 503;
        await("not ready on 503", () -> !readiness.isReady(ClusterName.GREEN));
        await("the cause of a 503", () -> String.valueOf(problem(ClusterName.GREEN)).contains("Keycloak is starting"));
        status = 200;
        await("ready again", () -> readiness.isReady(ClusterName.GREEN));
        body = "{\"cluster\":\"GREEN\"}";
        await("not ready without a state", () -> !readiness.isReady(ClusterName.GREEN));
        body = REPORT;
        await("ready again", () -> readiness.isReady(ClusterName.GREEN));
        hang = true;
        await("not ready on a timeout", () -> !readiness.isReady(ClusterName.GREEN));
    }

    @Test
    void warnsAtStartupForEachClusterThatSetsTheDeprecatedManagementUrl() {
        List<String> warnings = new CopyOnWriteArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                    warnings.add(new java.util.logging.SimpleFormatter().formatMessage(record));
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        java.util.logging.Logger logger = java.util.logging.Logger.getLogger(CaptureMonitor.class.getName());
        logger.addHandler(handler);
        CaptureMonitor withOption = new CaptureMonitor(vertx, config(Map.of("switchyard.clusters.blue.management-url", "http://blue:9000")),
                new InMemoryStateStore(Mode.BLUE, Clock.systemUTC()), new ReadinessMonitor(), new ObjectMapper(), new ClusterVersions());
        try {
            withOption.start();
        } finally {
            withOption.close();
            logger.removeHandler(handler);
        }
        var deprecated = warnings.stream().filter(w -> w.contains("no longer used")).toList();
        assertEquals(1, deprecated.size(), warnings.toString());
        assertTrue(deprecated.get(0).contains("switchyard.clusters.blue.management-url"), deprecated.get(0));
        var insecure = warnings.stream().filter(w -> w.contains("uses http")).toList();
        assertEquals(2, insecure.size(), warnings.toString());
        assertTrue(insecure.get(0).contains("cluster BLUE (switchyard.clusters.blue.url)"), insecure.get(0));
        assertTrue(insecure.get(1).contains("cluster GREEN (switchyard.clusters.green.url)"), insecure.get(1));
    }
}
