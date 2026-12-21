// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.OpenTelemetry;
import io.vertx.core.Vertx;
import io.vertx.ext.web.Router;
import org.awaitility.Awaitility;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.proxy.common.BearerAuth;
import org.keycloak.switchyard.proxy.common.ConfigTest;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.common.Tracing;
import org.keycloak.switchyard.proxy.freeze.RulesDistribution;
import org.keycloak.switchyard.proxy.freeze.RulesFile;
import org.keycloak.switchyard.proxy.ingestion.InMemorySequencer;
import org.keycloak.switchyard.proxy.queue.InMemoryEventStore;
import org.keycloak.switchyard.proxy.routing.ControllerHoldFixture;
import org.keycloak.switchyard.proxy.routing.DesiredStates;
import org.keycloak.switchyard.proxy.state.ControllerState;
import org.keycloak.switchyard.proxy.state.InMemoryStateStore;
import org.keycloak.switchyard.proxy.state.ProxyMembership;

/**
 * A controller for tests of the proxy role: the real protocol routes, membership, desired state and hold over a real listener, with an in-memory state and queue.
 * One instance serves the whole test JVM on a fixed port, started before the proxy that polls it.
 * A test application runs in its own class loader, so the tests change the controller's state through its {@code /test} routes, which {@link #states()} and the other static methods wrap.
 */
public final class StubController {

    public static final int PORT = 19400;
    /** The version of the test application, which the proxy must share or it refuses the configuration as a version mismatch. */
    public static final String VERSION = "0.0.0-test";
    public static final String SECRET = "test-secret-at-least-32-bytes-long";

    private static final String STARTED = "stub-controller.test.started";
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    private final InMemoryStateStore store = new InMemoryStateStore(Mode.BLUE, Clock.systemUTC());
    private final InMemoryEventStore events = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC());
    private final ProxyMembership membership = new ProxyMembership(store);
    private final Vertx vertx = Vertx.vertx();
    private ControllerProtocolRoutes routes;
    private SwitchyardConfig config;
    private volatile String rulesPath = "";

    /** Starts the stub once for the JVM, whichever class loader asks first. */
    public static void ensure() {
        synchronized (System.getProperties()) {
            if (System.getProperty(STARTED) == null) {
                new StubController().start();
                System.setProperty(STARTED, "true");
            }
        }
    }

    /** What a test changes of the controller's decisions; each change returns once every proxy applied it. */
    public interface States {
        boolean compareAndSet(Mode expected, Mode next, String by);

        void setCapture(CaptureState next, String by);

        Mode mode();

        CaptureState capture();
    }

    public static States states() {
        ensure();
        return new States() {
            @Override
            public boolean compareAndSet(Mode expected, Mode next, String by) {
                return Boolean.parseBoolean(call("mode", "from", expected.name(), "to", next.name()));
            }

            @Override
            public void setCapture(CaptureState next, String by) {
                call("capture", "state", next.name());
            }

            @Override
            public Mode mode() {
                return Mode.valueOf(call("state").split(" ")[0]);
            }

            @Override
            public CaptureState capture() {
                return CaptureState.valueOf(call("state").split(" ")[1]);
            }
        };
    }

    /** Returns the controller to mode BLUE and a decided, sleeping capture state without a pending change, as a test class starts. */
    public static void reset() {
        ensure();
        call("reset");
    }

    /** Serves the operator's rules file at {@code path}, or none, to the proxies from the next poll on. */
    public static void useRules(Path path) {
        ensure();
        call("rules", "path", path == null ? "" : path.toAbsolutePath().toString());
    }

    /** Queues a batch of the cluster BLUE for GREEN that holds requests of {@code user} and {@code session}; returns its sequence ID. */
    public static long queue(String user, String session) {
        return Long.parseLong(call("queue", "user", user, "session", session));
    }

    /** Delivers the queued batch, which releases the holds that wait for it. */
    public static void deliver(long seqId) {
        call("deliver", "seq", Long.toString(seqId));
    }

    /** Ends the polls in flight by a new desired version without a change, so the proxies report their counts in the next poll instead of after the long poll. */
    public static void nudge() {
        ensure();
        call("nudge");
    }

    /** The latest counts that the proxy with {@code instanceId} reported in a poll, as the controller keeps them, or a missing node while it reported none. */
    public static com.fasterxml.jackson.databind.JsonNode counters(String instanceId) {
        ensure();
        try {
            return new ObjectMapper().readTree(call("counters", "instance", instanceId));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String call(String operation, String... parameters) {
        var query = new StringBuilder();
        for (int i = 0; i < parameters.length; i += 2) {
            query.append(query.length() == 0 ? "?" : "&").append(parameters[i]).append('=').append(URLEncoder.encode(parameters[i + 1], StandardCharsets.UTF_8));
        }
        try {
            var response = CLIENT.send(HttpRequest.newBuilder(URI.create("http://localhost:" + PORT + "/test/" + operation + query)).POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException(operation + ": " + response.statusCode() + " " + response.body());
            }
            return response.body();
        } catch (java.io.IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private void start() {
        config = ConfigTest.map(Map.of("switchyard.secret", SECRET, "switchyard.role", "controller",
                "switchyard.clusters.blue.url", "http://localhost:1", "switchyard.clusters.green.url", "http://localhost:2",
                "switchyard.hold.timeout", "1s"));
        store.setCapture(CaptureState.SLEEPING, "test");
        routes = new ControllerProtocolRoutes();
        routes.auth = new BearerAuth(SECRET);
        routes.mapper = new ObjectMapper();
        routes.vertx = vertx;
        routes.membership = membership;
        routes.shutdown = new ControllerShutdown();
        routes.store = store;
        applyRules("");
        routes.hold = ControllerHoldFixture.create(vertx, config, events, store);
        routes.tracing = new Tracing(OpenTelemetry.noop(), true);
        Router router = Router.router(vertx);
        routes.register(router);
        router.post("/test/:operation").handler(ctx -> vertx.<String>executeBlocking(() -> operate(ctx.pathParam("operation"), ctx.request()), false)
                .onSuccess(result -> ctx.response().end(result)).onFailure(e -> ctx.response().setStatusCode(500).end(String.valueOf(e))));
        vertx.setPeriodic(20, id -> vertx.executeBlocking(() -> {
            routes.desiredStates.publishChange();
            return null;
        }));
        try {
            vertx.createHttpServer().requestHandler(router).listen(PORT, "localhost").toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String operate(String operation, io.vertx.core.http.HttpServerRequest request) {
        switch (operation) {
            case "state" -> {
                var state = store.current();
                return state.mode() + " " + state.capture();
            }
            case "mode" -> {
                boolean changed = store.compareAndSet(Mode.valueOf(request.getParam("from")), Mode.valueOf(request.getParam("to")), "test");
                awaitApplied();
                return Boolean.toString(changed);
            }
            case "reset" -> {
                for (Mode mode : Mode.values()) {
                    store.compareAndSet(mode, Mode.BLUE, "test");
                }
                store.setCapture(CaptureState.SLEEPING, "test");
                var c = store.current().controller();
                store.compareAndSetController(c, new ControllerState(c.desiredVersion(), null, null, c.counterHighWater(), c.sessionHighWater(), c.members(), c.releaseVersion()));
                awaitApplied();
                return "ok";
            }
            case "nudge" -> {
                while (true) {
                    var c = store.current().controller();
                    if (store.compareAndSetController(c, c.published(Math.addExact(c.desiredVersion(), 1), c.returnBarrier()))) {
                        return "ok";
                    }
                }
            }
            case "capture" -> {
                store.setCapture(CaptureState.valueOf(request.getParam("state")), "test");
                awaitApplied();
                return "ok";
            }
            case "rules" -> {
                applyRules(request.getParam("path"));
                awaitApplied();
                return "ok";
            }
            case "counters" -> {
                var sample = membership.latestCounters(request.getParam("instance"));
                return sample == null ? "null" : sample.counters().toJson(new ObjectMapper()).toString();
            }
            case "queue" -> {
                String user = request.getParam("user");
                String session = request.getParam("session");
                return Long.toString(events.store(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "0123456789abcdef", "hold-realm", 1L,
                        List.of(user), List.of(session), null, List.of(SwitchyardItem.of(new SessionLogout(session, user), TestBodies.NONCE, TestBodies.BODY, null, null)), null, null, null, null)));
            }
            case "deliver" -> {
                long seqId = Long.parseLong(request.getParam("seq"));
                if (events.claim(ClusterName.GREEN, seqId).isEmpty()) {
                    throw new IllegalStateException("batch " + seqId + " is not claimable");
                }
                events.complete(seqId, DeliveryOutcome.APPLIED, null);
                return "ok";
            }
            default -> throw new IllegalArgumentException(operation);
        }
    }

    private synchronized void applyRules(String path) {
        if (path.equals(rulesPath) && routes.desiredStates != null) {
            return;
        }
        rulesPath = path;
        SwitchyardConfig withRules = (SwitchyardConfig) Proxy.newProxyInstance(SwitchyardConfig.class.getClassLoader(), new Class<?>[] {SwitchyardConfig.class},
                (proxy, method, args) -> method.getName().equals("rulesFile") ? Optional.of(path).filter(p -> !p.isEmpty()) : method.invoke(config, args));
        var rules = new RulesDistribution(new RulesFile(withRules), store);
        routes.desiredStates = new DesiredStates(store, membership, rules, VERSION, Clock.systemUTC());
    }

    /** Waits until every active proxy reports the version that the changes so far have. */
    private void awaitApplied() {
        routes.desiredStates.publishChange();
        long version = store.current().controller().desiredVersion();
        Awaitility.await("every proxy applies version " + version).atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(5)).until(() ->
                store.current().controller().members().values().stream().filter(m -> m.state() == ControllerState.MemberState.ACTIVE).allMatch(m -> {
                    var sample = membership.latestSample(m.instanceId());
                    return sample != null && sample.appliedVersion() != null && sample.appliedVersion() >= version;
                }));
    }
}
