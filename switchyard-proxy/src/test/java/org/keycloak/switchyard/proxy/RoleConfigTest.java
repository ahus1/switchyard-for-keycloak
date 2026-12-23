// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.smallrye.config.SmallRyeConfigBuilder;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.ext.web.Route;
import io.vertx.ext.web.Router;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.ConfigProvider;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.proxy.common.ConfigTest;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;

/** The proxy role: what a missing or invalid role, controller URL or instance ID does, and that a started proxy has only its own services, listeners and checks (R-CFG-18, R-CFG-19, R-PRX-142). */
@QuarkusTest
@TestProfile(RoleConfigTest.Proxy.class)
class RoleConfigTest {

    private static final Path STATE_DIRECTORY = Path.of("target", "role-config-state");
    private static final Path SPILL_DIRECTORY = Path.of("target", "role-config-spill");
    private static final int BLUE_PORT = 18081;

    public static class Proxy extends ProxyRoleProfile {
        @Override
        protected Map<String, String> options() {
            return Map.of("switchyard.state.directory", STATE_DIRECTORY.toString(), "switchyard.queue.spill-directory", SPILL_DIRECTORY.toString());
        }
    }

    private static Vertx vertx;
    private static HttpServer blue;
    private static final java.util.List<String> probes = new java.util.concurrent.CopyOnWriteArrayList<>();

    @TestHTTPResource
    URL publicUrl;

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    @Inject
    Router router;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    static void startCluster() throws Exception {
        vertx = Vertx.vertx();
        blue = vertx.createHttpServer().requestHandler(request -> {
            if (request.path().contains("/switchyard/")) {
                probes.add(request.path());
            }
            request.response().setStatusCode(418).end("from the cluster");
        }).listen(BLUE_PORT)
                .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @AfterAll
    static void stopCluster() throws Exception {
        blue.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static Map<String, String> withoutRole() {
        var properties = new HashMap<>(ConfigTest.REQUIRED);
        properties.put("switchyard.queue.spill-directory", "spill");
        return properties;
    }

    private static void read(Map<String, String> properties) {
        new SmallRyeConfigBuilder().addDefaultInterceptors().addDiscoveredConverters().withMapping(SwitchyardConfig.class)
                .withSources(new io.smallrye.config.PropertiesConfigSource(properties, "test", 100)).build();
    }

    @Test
    void theRuntimeHasTheProxyShutdownTimeoutAndNoDelayInTheTestProfile() {
        var config = ConfigProvider.getConfig();
        assertEquals("0s", config.getValue("quarkus.shutdown.delay", String.class));
        assertEquals("20s", config.getValue("quarkus.shutdown.timeout", String.class));
        assertTrue(config.getValue("quarkus.shutdown.delay-enabled", Boolean.class));
    }

    @Test
    void aMissingRoleFailsTheConfigurationWithoutADefault() {
        var failure = assertThrows(RuntimeException.class, () -> read(withoutRole()));
        assertTrue(failure.getMessage().contains("switchyard.role"), failure.getMessage());
    }

    @Test
    void anInvalidRoleFailsTheConfiguration() {
        for (String role : new String[] {"monolith", "both", ""}) {
            var properties = withoutRole();
            properties.put("switchyard.role", role);
            assertThrows(RuntimeException.class, () -> read(properties), role);
        }
    }

    @Test
    void bothRolesAreRead() {
        for (String role : new String[] {"proxy", "controller"}) {
            var properties = withoutRole();
            properties.put("switchyard.role", role);
            read(properties);
        }
    }

    // R-PRX-162
    @Test
    void aControllerWithANegativeBacklogLimitRefusesToStart() {
        var properties = new HashMap<>(ConfigTest.REQUIRED);
        properties.put("switchyard.drain.max-backlog", "-1");
        var negative = ConfigTest.map(properties);
        assertTrue(assertThrows(IllegalStateException.class, () -> RoleStartup.maxBacklog(negative)).getMessage().contains("switchyard.drain.max-backlog"));
        properties.put("switchyard.drain.max-backlog", "0");
        assertEquals(0, RoleStartup.maxBacklog(ConfigTest.map(properties)));
    }

    @Test
    void aProxyWithoutAUsableControllerUrlOrInstanceIdRefusesToStart() {
        var properties = new HashMap<>(ConfigTest.REQUIRED);
        properties.put("switchyard.role", "proxy");
        var none = ConfigTest.map(properties);
        assertThrows(IllegalStateException.class, () -> RoleStartup.controllerUrl(none));
        assertThrows(IllegalStateException.class, () -> RoleStartup.instanceId(none));

        properties.put("switchyard.controller.url", "ftp://controller:8080");
        properties.put("switchyard.instance-id", " ");
        var invalid = ConfigTest.map(properties);
        assertThrows(IllegalStateException.class, () -> RoleStartup.controllerUrl(invalid));
        assertThrows(IllegalStateException.class, () -> RoleStartup.instanceId(invalid));

        properties.put("switchyard.controller.url", "https://controller:8080");
        properties.put("switchyard.instance-id", "proxy-0");
        var valid = ConfigTest.map(properties);
        assertEquals(URI.create("https://controller:8080"), RoleStartup.controllerUrl(valid));
        assertEquals("proxy-0", RoleStartup.instanceId(valid));
    }

    @Test
    void theProxyCreatesNeitherTheAutomaticPreflightNorThePreflightAndProbesNoFacts() throws Exception {
        var created = io.quarkus.arc.Arc.container().getActiveContext(jakarta.inject.Singleton.class).getState().getContextualInstances().values().stream()
                .map(instance -> instance.getClass().getName()).toList();
        assertFalse(created.stream().anyMatch(name -> name.contains("AutomaticPreflight") || name.contains("Preflight")), created.toString());
        var applicationScoped = io.quarkus.arc.Arc.container().getActiveContext(jakarta.enterprise.context.ApplicationScoped.class).getState().getContextualInstances()
                .keySet().stream().map(bean -> bean.getBeanClass().getName()).toList();
        assertFalse(applicationScoped.stream().anyMatch(name -> name.endsWith(".Preflight") || name.endsWith(".CaptureMonitor")), applicationScoped.toString());
        assertEquals(List.of(), probes);
    }

    @Test
    void theProxyCreatesNoStateFileSpillOrQueueDirectory() {
        assertFalse(Files.exists(STATE_DIRECTORY), "no state directory");
        assertFalse(Files.exists(SPILL_DIRECTORY), "no spill directory");
    }

    private HttpResponse<String> get(int port, String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void theProxyReportsOnlyItsOwnChecksAndMetrics() throws Exception {
        var ready = get(managementPort, "/q/health/ready");
        assertEquals(200, ready.statusCode(), ready.body());
        assertTrue(ready.body().contains("controller configuration applied"), ready.body());
        assertTrue(ready.body().contains("public routes serving"), ready.body());
        assertFalse(ready.body().contains("controller routes serving"), ready.body());
        assertFalse(ready.body().contains("state read"), ready.body());
        assertFalse(ready.body().contains("controller state ready"), ready.body());
        assertFalse(ready.body().contains("write freeze decided"), ready.body());

        String metrics = get(managementPort, "/q/metrics").body();
        assertTrue(metrics.contains("switchyard_proxy_applied_mode"), metrics);
        assertFalse(metrics.contains("switchyard_controller_"), metrics);
        assertFalse(metrics.contains("switchyard_mode{"), metrics);
    }

    @Test
    void noRouteOfTheProxyNamesAControlFunction() throws Exception {
        for (Route route : router.getRoutes()) {
            String path = route.getPath();
            assertFalse(path != null && path.contains("switchyard"), path);
        }
        for (String path : new String[] {"/q/switchyard/status", "/q/switchyard/capture", "/q/switchyard/proxy/poll", "/q/switchyard/rules/reload", "/q/switchyard/ingest"}) {
            assertEquals(404, get(managementPort, path).statusCode(), "the management listener serves " + path);
        }
    }

    @Test
    void thePublicListenerPassesControlPathsToTheClusterAsOrdinaryTraffic() throws Exception {
        for (String path : new String[] {"/q/switchyard/status", "/q/switchyard/proxy/poll", "/q/switchyard/rules/reload"}) {
            var response = get(publicUrl.getPort(), path);
            assertEquals(418, response.statusCode(), path);
            assertEquals("from the cluster", response.body(), path);
        }
        assertEquals(404, get(publicUrl.getPort(), "/realms/master/switchyard/capture").statusCode(), "the extension's paths stay refused");
    }
}
