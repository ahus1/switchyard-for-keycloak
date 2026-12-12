// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.trace.Span;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SingleUseKeys;
import org.keycloak.switchyard.proxy.common.BearerCaller;
import org.keycloak.switchyard.proxy.common.KeycloakPath;
import org.keycloak.switchyard.proxy.common.RateLimitedLog;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.common.Tracing;
import org.keycloak.switchyard.proxy.routing.ControllerHold.Outcome;

/**
 * Holds a public request while a batch queued for its target names the request's user or session (R-PRX-19 … R-PRX-22, D-47).
 * The names come from unverified JWT payloads, because they only delay a request; nothing of a token is logged (R-CFG-4).
 */
@ApplicationScoped
public class RequestHold {

    static final String IDENTITY_COOKIE = "KEYCLOAK_IDENTITY";
    static final List<String> TOKEN_PARAMETERS = List.of("refresh_token", "token", "id_token_hint");
    private static final String CIBA_GRANT = "urn:openid:params:grant-type:ciba";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final class Counters {
        final AtomicInteger current = new AtomicInteger();
        final AtomicLong held = new AtomicLong();
        final AtomicLong timeouts = new AtomicLong();
        final AtomicLong overflows = new AtomicLong();
    }

    @Inject
    Vertx vertx;

    @Inject
    SwitchyardConfig config;

    @Inject
    ControllerHold controller;

    @Inject
    RoutingMetrics metrics;

    @Inject
    Tracing tracing;

    /** Set only in the proxy role, where the hold runs on the controller; without it the hold runs in-process. */
    ControllerHoldCaller remote;

    /** Makes the hold call the controller; the proxy role does it at its start. */
    public void remote(ControllerHoldCaller caller) {
        remote = caller;
    }

    private static final Logger LOG = Logger.getLogger(RequestHold.class);

    /** Package-private for tests, which replace it to see every warning. */
    RateLimitedLog warnings = new RateLimitedLog(LOG);

    private final Map<ClusterName, Counters> counters = new EnumMap<>(ClusterName.class);

    public RequestHold() {
        for (ClusterName name : ClusterName.values()) {
            counters.put(name, new Counters());
        }
    }

    int current(ClusterName target) {
        return counters.get(target).current.get();
    }

    public long held(ClusterName target) {
        return counters.get(target).held.get();
    }

    public long timeouts(ClusterName target) {
        return counters.get(target).timeouts.get();
    }

    public long overflows(ClusterName target) {
        return counters.get(target).overflows.get();
    }

    /** Completes when no open batch for the target names any of the keys, or when the hold timeout has passed; it never fails. */
    Future<Void> await(ClusterName target, Set<String> keys) {
        return await(target, keys, Promise.<Void>promise().future());
    }

    /** As {@link #await(ClusterName, Set)}, and also completes, freeing its slot, when {@code gone} completes, as the request's connection closed (R-PRX-98). */
    Future<Void> await(ClusterName target, Set<String> keys, Future<Void> gone) {
        Map<String, String> sources = new LinkedHashMap<>();
        keys.forEach(key -> sources.put(key, "unspecified"));
        return await(target, sources, gone, HoldContext.UNKNOWN);
    }

    /** The keys of a request with the source of each, which a warning names: a cookie, token parameter, bearer token or path. */
    static void addKeys(Map<String, String> into, String source, Set<String> keys) {
        keys.forEach(key -> into.putIfAbsent(key, source));
    }

    /** As {@link #await(ClusterName, Set, Future)}, for keys with their sources and the request that a warning names. */
    Future<Void> await(ClusterName target, Map<String, String> keys, Future<Void> gone, HoldContext request) {
        if (keys.isEmpty()) {
            return Future.succeededFuture();
        }
        return remote != null ? awaitRemote(target, keys, gone, request) : awaitLocal(target, keys.keySet(), gone);
    }

    /** The hold of a process that runs the controller's wait in-process, as the unit tests of the hold do; its limit is the limit. */
    private Future<Void> awaitLocal(ClusterName target, Set<String> keys, Future<Void> gone) {
        Counters c = counters.get(target);
        Context context = vertx.getOrCreateContext();
        ControllerHold.Wait wait = controller.start(target, keys, context, gone, config.hold().maxRequests());
        if (wait.immediate() == Outcome.NONE) {
            return Future.succeededFuture();
        }
        if (wait.immediate() == Outcome.OVERFLOW) {
            overflowed(c, target, keys);
            return Future.succeededFuture();
        }
        c.current.incrementAndGet();
        c.held.incrementAndGet();
        Span span = tracing.startHold(target, keys.size(), tracing.enabled() ? controller.blockingContexts(target, keys, Tracing.MAX_HOLD_LINKS) : List.of());
        return wait.done().map(outcome -> {
            if (outcome == Outcome.TIMEOUT) {
                c.timeouts.incrementAndGet();
            }
            metrics.held(target, outcome == Outcome.TIMEOUT);
            c.current.decrementAndGet();
            tracing.endHold(span, endName(outcome));
            return null;
        });
    }

    private void overflowed(Counters c, ClusterName target, Set<String> keys) {
        c.overflows.incrementAndGet();
        tracing.endHold(tracing.startHold(target, keys.size(), List.of()), "overflow");
    }

    private static String endName(Outcome outcome) {
        return switch (outcome) {
            case CANCELLED -> "cancelled";
            case TIMEOUT -> "timeout";
            default -> "released";
        };
    }

    /**
     * The hold of a proxy that asks the controller: it is not asked while the controller is established as unreachable, and then forwards at once (R-PRX-135).
     * Each key of at most {@link ControllerHoldCaller#MAX_KEY_BYTES} in UTF-8 goes to the controller, and a larger one is omitted with a warning that names its source;
     * a request left without keys, or whose serialized call exceeds {@link ControllerHoldCaller#MAX_CALL_BYTES}, is forwarded without a call (R-PRX-132).
     * The limit is the proxy's alone: a request takes a slot of its target before the call, and a request at the limit is forwarded and counted as an overflow at once, without a call (R-PRX-19, R-PRX-21).
     * The proxy enforces the hold timeout itself, so a controller that does not answer in time is a timeout, not an outage; only a failed call is one (R-PRX-135).
     * The hold span begins with the request's hold and its context travels with the call; it ends on every outcome, recorded as a hold only when the controller held the request.
     */
    private Future<Void> awaitRemote(ClusterName target, Map<String, String> sources, Future<Void> gone, HoldContext request) {
        if (remote.bypassed()) {
            return Future.succeededFuture();
        }
        Set<String> keys = new LinkedHashSet<>();
        sources.forEach((key, source) -> {
            int size = key.getBytes(StandardCharsets.UTF_8).length;
            if (size > ControllerHoldCaller.MAX_KEY_BYTES) {
                warn(target, request, source, size, ControllerHoldCaller.MAX_KEY_BYTES,
                        "A key is over the limit and is omitted; the request is held for its other keys, and a batch that names only the omitted key does not delay it");
            } else {
                keys.add(key);
            }
        });
        if (keys.isEmpty()) {
            return Future.succeededFuture();
        }
        String body = ControllerHoldCaller.serialize(target, keys);
        int callSize = body.getBytes(StandardCharsets.UTF_8).length;
        if (callSize > ControllerHoldCaller.MAX_CALL_BYTES) {
            warn(target, request, null, callSize, ControllerHoldCaller.MAX_CALL_BYTES,
                    "A hold call is over the limit; the request is forwarded without a hold, and a batch for its keys does not delay it");
            return Future.succeededFuture();
        }
        Counters c = counters.get(target);
        Instant began = Instant.now();
        io.opentelemetry.context.Context parent = io.opentelemetry.context.Context.current();
        if (c.current.incrementAndGet() > config.hold().maxRequests()) {
            c.current.decrementAndGet();
            c.overflows.incrementAndGet();
            tracing.endHold(tracing.startHold(target, keys.size(), List.of(), began, parent), "overflow");
            return Future.succeededFuture();
        }
        Context context = vertx.getOrCreateContext();
        Promise<Void> done = Promise.promise();
        Span holdSpan = tracing.startHold(target, keys.size(), List.of(), began, parent);
        ControllerHoldCaller.Call call = remote.call(body, tracing.headersOf(holdSpan));
        boolean[] finished = new boolean[1];
        long[] timer = new long[1];
        BiConsumer<Outcome, Throwable> finish = (outcome, error) -> {
            if (finished[0]) {
                return;
            }
            finished[0] = true;
            vertx.cancelTimer(timer[0]);
            call.cancel();
            c.current.decrementAndGet();
            if (error == null && outcome == Outcome.REFUSED) {
                warnings.warn("refused", "The controller refused a hold call as malformed or too large; the request is forwarded without a hold");
            }
            if (error == null && (outcome == Outcome.RELEASED || outcome == Outcome.TIMEOUT)) {
                c.held.incrementAndGet();
                boolean timedOut = outcome == Outcome.TIMEOUT;
                if (timedOut) {
                    c.timeouts.incrementAndGet();
                }
                metrics.held(target, timedOut);
                tracing.endHold(holdSpan, timedOut ? "timeout" : "released");
            } else if (error == null && outcome == Outcome.CANCELLED) {
                tracing.endHold(holdSpan, "cancelled");
            } else {
                tracing.endUnheld(holdSpan, error != null || outcome == Outcome.REFUSED);
            }
            done.complete();
        };
        timer[0] = vertx.setTimer(Math.max(1, config.hold().timeout().toMillis()), id -> context.runOnContext(x -> finish.accept(Outcome.TIMEOUT, null)));
        call.result().whenComplete((outcome, error) -> context.runOnContext(x -> finish.accept(outcome, error)));
        gone.onSuccess(v -> context.runOnContext(x -> finish.accept(Outcome.CANCELLED, null)));
        return done.future();
    }

    /** A warning for each occurrence, as R-PRX-132 requires, with only what R-PRX-132 names: fixed words, sizes, the target, the method, the endpoint category, a path template and the trace ID. */
    private void warn(ClusterName target, HoldContext request, String source, long size, long limit, String what) {
        io.opentelemetry.api.trace.SpanContext span = Span.current().getSpanContext();
        String trace = span.isValid() ? span.getTraceId() : null;
        LOG.warnf("%s (%d bytes, limit %d). Target %s, %s request, endpoint %s%s%s%s.", what, size, limit, target.name(), request.method(), request.category(),
                request.template() == null ? "" : ", path " + request.template(), source == null ? "" : ", source " + source,
                trace == null ? "" : ", trace " + trace);
    }

    /** The ordering keys {@code u:<sub>} and {@code s:<sid>} that the identity cookie names (R-PRX-20). */
    static Set<String> cookieKeys(List<String> cookieHeaders) {
        Set<String> keys = new HashSet<>();
        for (String header : cookieHeaders) {
            for (String cookie : header.split(";")) {
                String trimmed = cookie.trim();
                if (trimmed.startsWith(IDENTITY_COOKIE + "=")) {
                    keys.addAll(tokenKeys(trimmed.substring(IDENTITY_COOKIE.length() + 1)));
                }
            }
        }
        return keys;
    }

    /** The ordering keys that the token parameters of a form or query string name (R-PRX-20). */
    static Set<String> parameterKeys(String form) {
        Set<String> keys = new HashSet<>();
        if (form == null) {
            return keys;
        }
        for (String pair : form.split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0 && TOKEN_PARAMETERS.contains(decode(pair.substring(0, equals)))) {
                keys.addAll(tokenKeys(decode(pair.substring(equals + 1))));
            }
        }
        return keys;
    }

    /**
     * The keys of the token endpoint's form: those of {@link #parameterKeys}, {@code k:<hash>} of the single-use key {@code dc.<device_code>}
     * of a device code, and {@code r:<realm>} for a CIBA grant, whose encrypted {@code auth_req_id} does not name its key (R-PRX-64, R-PRX-65).
     */
    public static Set<String> formKeys(String form, String realm) {
        Set<String> keys = parameterKeys(form);
        if (form == null) {
            return keys;
        }
        for (String pair : form.split("&")) {
            int equals = pair.indexOf('=');
            if (equals <= 0) {
                continue;
            }
            String name = decode(pair.substring(0, equals));
            String value = decode(pair.substring(equals + 1));
            if (name.equals("device_code") && !value.isEmpty()) {
                keys.add("k:" + SingleUseKeys.hash("dc." + value));
            } else if (name.equals("grant_type") && value.equals(CIBA_GRANT) && realm != null) {
                keys.add("r:" + realm);
            }
        }
        return keys;
    }

    /** Adds the {@link #formKeys form keys} with their sources: the realm key of a CIBA grant comes from the request path, every other key from the form. */
    static void addFormKeys(Map<String, String> keys, String form, String realm) {
        Set<String> fromForm = formKeys(form, null);
        addKeys(keys, "token parameter", fromForm);
        Set<String> all = formKeys(form, realm);
        all.removeAll(fromForm);
        addKeys(keys, "path", all);
    }

    /** The realm name of a {@code /realms/{realm}/...} path as Keycloak decodes it, or {@code null} when the path names none. */
    static String realmOf(String path) {
        try {
            List<String> segments = KeycloakPath.forms(path).get(0);
            return segments.size() > 2 && segments.get(0).equals("realms") ? segments.get(1) : null;
        } catch (KeycloakPath.MalformedPathException e) {
            return null;
        }
    }

    /**
     * The ordering keys that an admin, admin console or SCIM path names (R-PRX-58): {@code u:<id>} after each {@code users} segment
     * below {@code admin/realms/{realm}/} or {@code admin/api/{realm}/}, {@code s:<id>} for {@code admin/realms/{realm}/sessions/{id}} (and the same below {@code admin/api}) and {@code u:<id>} for
     * {@code realms/{realm}/scim/v2/Users/{id}}; every form that Keycloak may resolve counts, a malformed path names nothing.
     */
    static Set<String> adminKeys(String path) {
        Set<String> keys = new HashSet<>();
        List<List<String>> forms;
        try {
            forms = KeycloakPath.forms(path);
        } catch (KeycloakPath.MalformedPathException e) {
            return keys;
        }
        for (List<String> segments : forms) {
            int size = segments.size();
            if (size >= 5 && segments.get(0).equals("admin") && (segments.get(1).equals("realms") || segments.get(1).equals("api"))) {
                for (int i = 3; i < size - 1; i++) {
                    if (segments.get(i).equals("users")) {
                        keys.add("u:" + segments.get(i + 1));
                    }
                }
                if (segments.get(3).equals("sessions")) {
                    keys.add("s:" + segments.get(4));
                }
            } else if (size >= 6 && segments.get(0).equals("realms") && segments.get(2).equals("scim")
                    && segments.get(3).equals("v2") && segments.get(4).equals("Users")) {
                keys.add("u:" + segments.get(5));
            }
        }
        return keys;
    }

    /** The ordering keys of the JWT that an {@code Authorization: Bearer} header carries; an opaque, encrypted, malformed or oversized token names nothing. */
    static Set<String> bearerKeys(String authorization) {
        String scheme = "Bearer ";
        if (authorization == null || authorization.length() > BearerCaller.MAX_HEADER_CHARS
                || !authorization.regionMatches(true, 0, scheme, 0, scheme.length())) {
            return Set.of();
        }
        String token = authorization.substring(scheme.length()).strip();
        return token.split("\\.", -1).length == 3 ? tokenKeys(token) : Set.of();
    }

    /** Reads {@code sub} and {@code sid} from the payload of a JWT without checking its signature; anything malformed names nothing. */
    static Set<String> tokenKeys(String jwt) {
        String[] parts = jwt.split("\\.", -1);
        if (parts.length < 2) {
            return Set.of();
        }
        try {
            JsonNode payload = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[1]));
            Set<String> keys = new HashSet<>();
            if (payload.path("sub").isTextual()) {
                keys.add("u:" + payload.get("sub").asText());
            }
            if (payload.path("sid").isTextual()) {
                keys.add("s:" + payload.get("sid").asText());
            }
            return keys;
        } catch (Exception e) {
            return Set.of();
        }
    }

    private static String decode(String component) {
        try {
            return URLDecoder.decode(component, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return "";
        }
    }
}
