// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.trace.Span;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SingleUseKeys;

/**
 * Holds a public request while a batch queued for its target names the request's user or session (R-PRX-19 … R-PRX-22, D-47).
 * The names come from unverified JWT payloads, because they only delay a request; nothing of a token is logged (R-CFG-4).
 */
@ApplicationScoped
public class RequestHold {

    static final String IDENTITY_COOKIE = "KEYCLOAK_IDENTITY";
    static final List<String> TOKEN_PARAMETERS = List.of("refresh_token", "token", "id_token_hint");
    private static final String CIBA_GRANT = "urn:openid:params:grant-type:ciba";
    private static final long RECHECK_MILLIS = 25;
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
    SwitchyardEventStore store;

    @Inject
    ProxyMetrics metrics;

    private final Map<ClusterName, Counters> counters = new EnumMap<>(ClusterName.class);

    public RequestHold() {
        for (ClusterName name : ClusterName.values()) {
            counters.put(name, new Counters());
        }
    }

    long held(ClusterName target) {
        return counters.get(target).held.get();
    }

    long timeouts(ClusterName target) {
        return counters.get(target).timeouts.get();
    }

    long overflows(ClusterName target) {
        return counters.get(target).overflows.get();
    }

    /** Completes when no open batch for the target names any of the keys, or when the hold timeout has passed; it never fails. */
    Future<Void> await(ClusterName target, Set<String> keys) {
        if (keys.isEmpty() || !store.hasOpen(target, keys)) {
            return Future.succeededFuture();
        }
        Counters c = counters.get(target);
        if (c.current.incrementAndGet() > config.hold().maxRequests()) {
            c.current.decrementAndGet();
            c.overflows.incrementAndGet();
            record(Span.current(), 0, "overflow");
            return Future.succeededFuture();
        }
        c.held.incrementAndGet();
        long deadline = System.nanoTime() + config.hold().timeout().toNanos();
        Promise<Void> done = Promise.promise();
        recheck(target, keys, c, deadline, done, Span.current(), System.nanoTime());
        return done.future();
    }

    private void recheck(ClusterName target, Set<String> keys, Counters c, long deadline, Promise<Void> done, Span span, long start) {
        vertx.setTimer(RECHECK_MILLIS, id -> {
            boolean open = store.hasOpen(target, keys);
            boolean expired = System.nanoTime() - deadline >= 0;
            if (open && !expired) {
                recheck(target, keys, c, deadline, done, span, start);
                return;
            }
            if (open) {
                c.timeouts.incrementAndGet();
            }
            metrics.held(target, open);
            c.current.decrementAndGet();
            record(span, (System.nanoTime() - start) / 1_000_000, open ? "timeout" : "released");
            done.complete();
        });
    }

    /**
     * Adds the hold to the public request's server span (R-TRC-5): {@code released} when no open batch names the request any longer,
     * {@code timeout} when the hold timeout passed first, and {@code overflow} (with no wait) when too many requests were already held.
     */
    private static void record(Span span, long millis, String outcome) {
        span.setAttribute("switchyard.hold.millis", millis);
        span.setAttribute("switchyard.hold.outcome", outcome);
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
    static Set<String> formKeys(String form, String realm) {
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
     * below {@code admin/realms/{realm}/}, {@code s:<id>} for {@code admin/realms/{realm}/sessions/{id}} and {@code u:<id>} for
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
            if (size >= 5 && segments.get(0).equals("admin") && segments.get(1).equals("realms")) {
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
