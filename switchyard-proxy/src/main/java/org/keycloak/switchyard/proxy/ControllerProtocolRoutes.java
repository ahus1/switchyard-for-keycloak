// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.proxy.common.BearerAuth;
import org.keycloak.switchyard.proxy.common.RateLimitedLog;
import org.keycloak.switchyard.proxy.common.Tracing;
import org.keycloak.switchyard.proxy.routing.ControllerHold;
import org.keycloak.switchyard.proxy.routing.DesiredStates;
import org.keycloak.switchyard.proxy.state.AppliedState;
import org.keycloak.switchyard.proxy.state.ControllerClient;
import org.keycloak.switchyard.proxy.state.ControllerProtocol;
import org.keycloak.switchyard.proxy.state.ProxyCounters;
import org.keycloak.switchyard.proxy.state.ProxyMembership;
import org.keycloak.switchyard.proxy.state.StateStore;

/**
 * The private protocol the public proxies call on the controller's regular listener (feature 027, R-PRX-115, R-PRX-117, R-PRX-132, R-CFG-18): the counter, registration,
 * session, poll, departure and hold calls under {@code /q/switchyard/proxy/}, each authenticated with the shared secret.
 * The control calls have a body limit of 16 KiB, the poll one of {@link ControllerProtocol#MAX_POLL_BODY_BYTES} and the hold one of 1 MiB, each enforced while the body arrives.
 */
@ApplicationScoped
public class ControllerProtocolRoutes {

    private static final Logger LOG = Logger.getLogger(ControllerProtocolRoutes.class);
    private static final String PREFIX = "/q/switchyard/proxy/*";
    private static final long MAX_CONTROL_BODY_BYTES = 16L * 1024;
    private static final int MAX_NAME_CHARS = 256;
    private static final int MAX_IN_FLIGHT_ENTRIES = 16;
    private static final long LONG_POLL_STEP_MILLIS = 100;

    @Inject
    BearerAuth auth;

    @Inject
    ObjectMapper mapper;

    @Inject
    Vertx vertx;

    @Inject
    ProxyMembership membership;

    @Inject
    StateStore store;

    @Inject
    DesiredStates desiredStates;

    @Inject
    ControllerHold hold;

    @Inject
    Tracing tracing;

    @Inject
    CaptureOperations captureOperations;

    @Inject
    ControllerShutdown shutdown;

    private final RateLimitedLog authFailures = new RateLimitedLog(LOG);

    /** Registers the routes; {@link RoleRoutes} calls it in the controller role only, before the routes that share the prefix {@code /q/switchyard/}. */
    public void register(Router router) {
        router.route(PREFIX).handler(this::authenticate);
        control(router, ControllerProtocol.COUNTER_PATH, (id, body) -> membership.issueCounter(id.instance(), id.incarnation(), number(body, "observedRegistration")));
        control(router, ControllerProtocol.REGISTER_PATH, (id, body) -> membership.register(id.instance(), id.incarnation(), number(body, "counter")));
        control(router, ControllerProtocol.SESSION_PATH, (id, body) -> membership.openSession(id.instance(), id.incarnation()));
        control(router, ControllerProtocol.DEPART_PATH, (id, body) -> membership.depart(id.instance(), id.incarnation(), number(body, "registrationCounter")));
        router.post(ControllerProtocol.POLL_PATH).handler(this::poll);
        router.post(ControllerProtocol.HOLD_PATH).handler(this::hold);
    }

    private record Identity(String instance, String incarnation) {
    }

    private interface Call {
        ProxyMembership.Result apply(Identity identity, JsonNode body);
    }

    private void control(Router router, String path, Call call) {
        router.post(path).handler(BodyHandler.create(false).setBodyLimit(MAX_CONTROL_BODY_BYTES)).blockingHandler(ctx -> {
            try {
                JsonNode body = mapper.readTree(ctx.body().buffer().getBytes());
                ProxyMembership.Result result = call.apply(identity(body), body);
                ctx.response().setStatusCode(ControllerProtocol.status(result)).putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                        .end(ControllerProtocol.body(result));
            } catch (IOException | IllegalArgumentException e) {
                ctx.response().setStatusCode(400).end();
            } catch (StateStore.StateWriteException e) {
                LOG.errorf("A proxy call on %s cannot be persisted: %s; the controller refuses the proxy's registration changes until the state directory is writable again, so restore the writable state volume",
                        path, e.getMessage());
                ctx.response().setStatusCode(503).end();
            }
        }, false);
    }

    private void authenticate(RoutingContext ctx) {
        if (auth.matches(ctx.request().getHeader(HttpHeaders.AUTHORIZATION))) {
            ctx.next();
            return;
        }
        var address = ctx.request().remoteAddress();
        String caller = address == null ? "unknown" : address.hostAddress() != null ? address.hostAddress() : address.host();
        authFailures.warn(caller, "Proxy request from %s failed authentication", caller);
        ctx.response().putHeader("WWW-Authenticate", "Bearer");
        refuse(ctx, 401);
    }

    /** Answers without reading the body: the connection closes after an HTTP/1.1 response, and what arrives meanwhile is dropped. */
    private static void refuse(RoutingContext ctx, int status) {
        HttpServerRequest request = ctx.request();
        request.pause();
        if (request.version() != HttpVersion.HTTP_2) {
            ctx.response().putHeader(HttpHeaders.CONNECTION, "close");
        }
        ctx.response().setStatusCode(status).end();
        request.handler(null);
        request.exceptionHandler(e -> {
        });
        request.resume();
    }

    private static Identity identity(JsonNode body) {
        return new Identity(name(body, "instanceId"), name(body, "incarnationId"));
    }

    private static String name(JsonNode body, String field) {
        JsonNode value = body.path(field);
        if (!value.isTextual() || value.asText().isBlank() || value.asText().length() > MAX_NAME_CHARS) {
            throw new IllegalArgumentException(field);
        }
        return value.asText();
    }

    private static long number(JsonNode body, String field) {
        JsonNode value = body.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.asLong() < 0) {
            throw new IllegalArgumentException(field);
        }
        return value.asLong();
    }

    private static Long optionalNumber(JsonNode body, String field) {
        return body.path(field).isMissingNode() || body.path(field).isNull() ? null : number(body, field);
    }

    private void poll(RoutingContext ctx) {
        HttpServerRequest request = ctx.request();
        request.pause();
        String length = request.getHeader(HttpHeaders.CONTENT_LENGTH);
        if (length != null) {
            try {
                if (Long.parseLong(length.trim()) > ControllerProtocol.MAX_POLL_BODY_BYTES) {
                    refuse(ctx, 413);
                    return;
                }
            } catch (NumberFormatException e) {
                refuse(ctx, 400);
                return;
            }
        }
        Buffer body = Buffer.buffer();
        boolean[] over = new boolean[1];
        request.handler(chunk -> {
            if (over[0]) {
                return;
            }
            if (body.length() + chunk.length() > ControllerProtocol.MAX_POLL_BODY_BYTES) {
                over[0] = true;
                request.handler(null);
                refuse(ctx, 413);
                return;
            }
            body.appendBuffer(chunk);
        });
        request.exceptionHandler(e -> {
            if (!over[0]) {
                over[0] = true;
                ctx.response().setStatusCode(400).end();
            }
        });
        request.endHandler(v -> {
            if (!over[0]) {
                answerPoll(ctx, body);
            }
        });
        request.resume();
    }

    private void answerPoll(RoutingContext ctx, Buffer body) {
        Identity id;
        long session;
        long sample;
        Long appliedVersion;
        AppliedState applied;
        Map<String, Long> inFlight = new LinkedHashMap<>();
        ProxyCounters counters;
        try {
            JsonNode node = mapper.readTree(body.getBytes());
            id = identity(node);
            session = number(node, "session");
            sample = number(node, "sampleCounter");
            appliedVersion = optionalNumber(node, "appliedVersion");
            applied = AppliedState.fromJson(node.path("applied"));
            JsonNode counts = node.path("inFlight");
            if (!counts.isObject() || counts.size() > MAX_IN_FLIGHT_ENTRIES) {
                throw new IllegalArgumentException("inFlight");
            }
            counts.fields().forEachRemaining(e -> inFlight.put(e.getKey(), number(counts, e.getKey())));
            counters = ProxyCounters.fromJson(node.path("counters"));
        } catch (IOException | IllegalArgumentException e) {
            ctx.response().setStatusCode(400).end();
            return;
        }
        Long reported = appliedVersion;
        vertx.<Object>executeBlocking(() -> {
            ProxyMembership.Result result = membership.report(id.instance(), id.incarnation(), session, sample, reported, applied, inFlight, counters);
            if (result.ok() && store.current().controller().pendingCapture() != null) {
                try {
                    captureOperations.resume();
                } catch (RuntimeException e) {
                    LOG.debugf("Resuming the capture operation after a report failed: %s", e.toString());
                }
            }
            return result.ok() ? desiredStates.current() : result;
        }, false).onSuccess(answer -> {
            if (answer instanceof ProxyMembership.Result result) {
                ctx.response().setStatusCode(ControllerProtocol.status(result)).putHeader(HttpHeaders.CONTENT_TYPE, "application/json").end(ControllerProtocol.body(result));
            } else {
                var desired = (org.keycloak.switchyard.proxy.state.DesiredState) answer;
                if (reported == null || reported != desired.version()) {
                    send(ctx, desired);
                } else {
                    longPoll(ctx, reported, desired.mode().draining() || desired.closing());
                }
            }
        }).onFailure(e -> fail(ctx, e));
    }

    /**
     * Holds the poll until the desired version differs from the one the proxy applied, for at most the long poll; the version is read from memory, never from a file.
     * The shutdown of the controller ends the hold at once, and a poll that meets it here is answered at once (R-PRX-145).
     * All of the poll's state belongs to its Vert.x context, which the timer, the disconnect and the wake-up all run on.
     */
    private void longPoll(RoutingContext ctx, long applied, boolean draining) {
        io.vertx.core.Context context = vertx.getOrCreateContext();
        long deadline = System.nanoTime() + (draining ? ControllerProtocol.DRAIN_LONG_POLL : ControllerProtocol.LONG_POLL).toNanos();
        long[] timer = new long[1];
        boolean[] done = new boolean[1];
        Runnable[] finish = new Runnable[1];
        ControllerShutdown.Waiter waiter = () -> context.runOnContext(v -> finish[0].run());
        finish[0] = () -> {
            if (done[0]) {
                return;
            }
            done[0] = true;
            vertx.cancelTimer(timer[0]);
            shutdown.unregister(waiter);
            vertx.<org.keycloak.switchyard.proxy.state.DesiredState>executeBlocking(desiredStates::current, false)
                    .onSuccess(desired -> send(ctx, desired)).onFailure(e -> fail(ctx, e));
        };
        ctx.response().closeHandler(v -> {
            done[0] = true;
            vertx.cancelTimer(timer[0]);
            shutdown.unregister(waiter);
        });
        timer[0] = vertx.setPeriodic(LONG_POLL_STEP_MILLIS, id -> {
            if (!done[0] && (store.current().controller().desiredVersion() != applied || System.nanoTime() - deadline >= 0)) {
                finish[0].run();
            }
        });
        if (!shutdown.register(waiter)) {
            finish[0].run();
        }
    }

    /** Answers with the desired state and whether the controller is shutting down at this moment, which only tells the proxy when to poll next. */
    private void send(RoutingContext ctx, org.keycloak.switchyard.proxy.state.DesiredState desired) {
        if (ctx.response().ended() || ctx.response().closed()) {
            return;
        }
        try {
            ObjectNode node = mapper.valueToTree(desired);
            node.put("controllerShuttingDown", shutdown.stopping());
            ctx.response().putHeader(HttpHeaders.CONTENT_TYPE, "application/json").end(mapper.writeValueAsString(node));
        } catch (IOException | RuntimeException e) {
            fail(ctx, e);
        }
    }

    private void fail(RoutingContext ctx, Throwable e) {
        if (e instanceof StateStore.StateWriteException) {
            LOG.errorf("A proxy's poll cannot be answered, as its state cannot be persisted: %s; restore the writable state volume of the controller", e.getMessage());
        } else {
            LOG.warnf("A proxy's poll cannot be answered: %s", e.toString());
        }
        if (!ctx.response().ended() && !ctx.response().closed()) {
            ctx.response().setStatusCode(503).end();
        }
    }

    private void hold(RoutingContext ctx) {
        HttpServerRequest request = ctx.request();
        request.pause();
        Promise<Void> gone = Promise.promise();
        ctx.response().closeHandler(v -> gone.tryComplete());
        Context parent = tracing.extract(request::getHeader);
        // Quarkus's own server span already extracts the header; the extracted context serves where there is none
        boolean adopt = Span.fromContext(parent).getSpanContext().isValid() && !Span.current().getSpanContext().isValid();
        Future<ControllerClient.Reply> reply;
        try (Scope ignored = adopt ? parent.makeCurrent() : Scope.noop()) {
            reply = hold.handle(request.getHeader(HttpHeaders.AUTHORIZATION), request, gone.future());
        }
        Function<ControllerClient.Reply, Future<Void>> respond = r -> {
            if (ctx.response().ended() || ctx.response().closed()) {
                return Future.succeededFuture();
            }
            if (r.status() != 200) {
                if (r.status() == 401) {
                    ctx.response().putHeader("WWW-Authenticate", "Bearer");
                }
                refuse(ctx, r.status());
                return Future.succeededFuture();
            }
            return ctx.response().putHeader(HttpHeaders.CONTENT_TYPE, "application/json").end(r.body());
        };
        reply.compose(respond).onFailure(e -> fail(ctx, e));
    }
}
