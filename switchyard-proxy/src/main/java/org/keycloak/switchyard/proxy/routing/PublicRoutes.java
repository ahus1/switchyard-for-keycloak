// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import io.opentelemetry.api.OpenTelemetry;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.HostAndPort;
import io.vertx.core.streams.ReadStream;
import io.vertx.ext.web.Router;
import io.vertx.httpproxy.Body;
import io.vertx.httpproxy.HttpProxy;
import io.vertx.httpproxy.ProxyContext;
import io.vertx.httpproxy.ProxyInterceptor;
import io.vertx.httpproxy.ProxyRequest;
import io.vertx.httpproxy.ProxyResponse;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.HttpClients;
import org.keycloak.switchyard.proxy.common.KeycloakPath;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.common.Tracing;
import org.keycloak.switchyard.proxy.freeze.WriteGate;
import org.keycloak.switchyard.proxy.state.LocalAdmission;
import org.keycloak.switchyard.proxy.state.ProxySnapshot;

/**
 * The public reverse proxy on the main HTTP server (R-PRX-1, R-PRX-2, R-PRX-8, R-PRX-39, R-PRX-40, R-PRX-9, R-PRX-14, R-PRX-16, R-PRX-17, R-PRX-18).
 * Bodies stream through, except small token request forms (R-PRX-6); the origin request is created asynchronously, so no thread waits for an upstream.
 */
@ApplicationScoped
public class PublicRoutes {

    private static final String CLUSTER_KEY = "switchyard.cluster";
    private static final String SNAPSHOT_KEY = "switchyard.snapshot";
    private static final String FORM_KEY = "switchyard.form";
    private static final int MAX_POOL_SIZE = 256;
    private static final java.time.Duration LIFETIME_GRACE = java.time.Duration.ofMinutes(5);
    private static final String FORM = "application/x-www-form-urlencoded";
    private static final Pattern TOKEN_PATH = Pattern.compile("/realms/[^/]+/protocol/openid-connect/token");
    private static final Pattern HOLD_FORM_PATH = Pattern
            .compile("/realms/[^/]+/protocol/openid-connect/(?:token(?:/introspect)?|revoke|logout)");
    private static final Pattern LOGOUT_PATH = Pattern.compile("/realms/[^/]+/protocol/openid-connect/logout");
    private static final String SAML_RESPONSE = "SAMLResponse";

    @Inject
    Vertx vertx;

    @Inject
    SwitchyardConfig config;

    @Inject
    LocalAdmission admission;

    @Inject
    RequestHold hold;

    @Inject
    WriteGate gate;

    @Inject
    Tracing tracing;

    @Inject
    OpenTelemetry telemetry;

    @ConfigProperty(name = "quarkus.otel.instrument.vertx-http", defaultValue = "true")
    boolean httpTracing;

    private HttpClient client;
    private TrustedProxies trustedProxies = TrustedProxies.NONE;
    private volatile boolean registered;
    private final Map<HttpServerRequest, LocalAdmission.Admission<ProxySnapshot>> admitted = new ConcurrentHashMap<>();
    private final Map<HttpServerRequest, Promise<Void>> closed = new ConcurrentHashMap<>();

    /** Registers the public routes; {@link RoleRoutes} calls it in the proxy role only. */
    public void register(Router router) {
        trustedProxies = TrustedProxies.parse(config.trustedProxies().orElse(List.of()));
        client = HttpClients.create(vertx, new HttpClientOptions(), new PoolOptions().setHttp1MaxSize(MAX_POOL_SIZE),
                config.connection().maxLifetime(), LIFETIME_GRACE);
        HttpProxy proxy = HttpProxy.reverseProxy(client);
        proxy.origin(this::originRequest);
        proxy.addInterceptor(new ProxyInterceptor() {
            @Override
            public Future<ProxyResponse> handleProxyRequest(ProxyContext context) {
                // the freeze and the route come from the one snapshot that counts the request, so a freeze that a proxy acknowledged covers every request it counted before
                return route(context).compose(admitted -> gate.check(context, admitted.state()).compose(refusal -> refusal != null
                        ? Future.succeededFuture(gate.respond(context, refusal))
                        : hold(context, admitted).compose(v -> context.sendRequest())));
            }

            @Override
            public Future<Void> handleProxyResponse(ProxyContext context) {
                gate.responded(context, context.response().getStatusCode());
                markResponse(context);
                Future<Void> relayed = ResponseRelay.send(context);
                return relayed != null ? relayed : context.sendResponse();
            }
        });
        router.route().handler(ctx -> {
            try {
                if (ExtensionPaths.matches(ctx.request().path())) {
                    ctx.response().setStatusCode(404).end();
                    return;
                }
            } catch (KeycloakPath.MalformedPathException e) {
                ctx.response().setStatusCode(400).end();
                return;
            }
            ctx.next();
        });
        router.route().handler(ctx -> {
            if (admission.snapshot() == null) {
                ctx.response().setStatusCode(503).putHeader("Retry-After", "1").end();
                return;
            }
            ctx.next();
        });
        router.route().handler(ctx -> {
            HttpServerRequest incoming = ctx.request();
            Promise<Void> gone = Promise.promise();
            closed.put(incoming, gone);
            ctx.addEndHandler(done -> {
                closed.remove(incoming);
                gone.tryComplete();
                release(incoming);
            });
            proxy.handle(incoming);
        });
        registered = true;
    }

    /** Whether the public routes are registered, so the proxy serves public traffic (R-PRX-49). */
    boolean serving() {
        return registered;
    }

    private void release(HttpServerRequest incoming) {
        LocalAdmission.Admission<ProxySnapshot> counted = admitted.remove(incoming);
        if (counted != null) {
            counted.release();
        }
    }

    @PreDestroy
    void close() {
        if (client != null) {
            client.close();
        }
    }

    /** Reads the small form that the route may depend on, then routes the request under the applied snapshot and counts it in one step. */
    private Future<LocalAdmission.Admission<ProxySnapshot>> route(ProxyContext context) {
        ProxyRequest request = context.request();
        streamBodyWithoutLength(request);
        ClusterName cookieMarker = stripCookieMarkers(request);
        ProxySnapshot seen = admission.snapshot();
        return readForm(request, seen != null && seen.mode().draining()).compose(form -> {
            String path = pathOf(request.getURI());
            boolean samlResponse = Routing.isSamlEndpoint(path)
                    && (hasParameter(queryOf(request.getURI()), SAML_RESPONSE) || hasParameter(form.body(), SAML_RESPONSE));
            context.set(FORM_KEY, form);
            LocalAdmission.Admission<ProxySnapshot> counted = admission.admit(
                    (snapshot, closing) -> Routing.route(snapshot.mode(), closing, path, samlResponse, cookieMarker, form.marker()));
            HttpServerRequest incoming = request.proxiedRequest();
            admitted.put(incoming, counted);
            if (incoming.response().ended() || incoming.response().closed()) {
                release(incoming);
            }
            context.set(CLUSTER_KEY, counted.cluster());
            context.set(SNAPSHOT_KEY, counted.state());
            return Future.succeededFuture(counted);
        });
    }

    /** Holds the request while the drain protects the keys it names, and prepares its headers (R-PRX-20). */
    private Future<Void> hold(ProxyContext context, LocalAdmission.Admission<ProxySnapshot> counted) {
        ProxyRequest request = context.request();
        Form form = context.get(FORM_KEY, Form.class);
        String path = pathOf(request.getURI());
        List<String> cookies = request.headers().getAll("Cookie");
        HttpServerRequest incoming = request.proxiedRequest();
        ClusterName target = counted.cluster();
        forwardHeaders(request);
        if (!counted.state().mode().draining()) {
            return Future.succeededFuture();
        }
        Map<String, String> keys = new LinkedHashMap<>();
        RequestHold.addKeys(keys, "cookie", RequestHold.cookieKeys(cookies));
        RequestHold.addFormKeys(keys, form.body(), RequestHold.realmOf(path));
        RequestHold.addKeys(keys, "path", RequestHold.adminKeys(path));
        RequestHold.addKeys(keys, "bearer token", RequestHold.bearerKeys(request.headers().get("Authorization")));
        if (LOGOUT_PATH.matcher(path).matches()) {
            RequestHold.addKeys(keys, "token parameter", RequestHold.parameterKeys(queryOf(request.getURI())));
        }
        Promise<Void> gone = closed.get(incoming);
        // the request ended before its form was read, so its hold ends at once
        return hold.await(target, keys, gone == null ? Future.succeededFuture() : gone.future(), HoldContext.of(incoming.method().name(), request.getURI()));
    }

    /**
     * HTTP/2 and HTTP/3 clients may send a body without {@code Content-Length}; vertx-http-proxy 4.5 then sends it upstream
     * unchunked, which fails and drops the body, so the request names chunked encoding for it, or has no body once it ended.
     */
    private static void streamBodyWithoutLength(ProxyRequest request) {
        HttpServerRequest incoming = request.proxiedRequest();
        HttpVersion version = incoming.version();
        if (version == HttpVersion.HTTP_1_0 || version == HttpVersion.HTTP_1_1 || incoming.headers().contains("Content-Length")
                || request.getBody() != null && request.getBody().length() >= 0) {
            return;
        }
        if (incoming.isEnded()) {
            request.setBody(null);
        } else {
            incoming.headers().set("Transfer-Encoding", "chunked");
        }
    }

    /** The code marker of a token request and its form body, if the proxy read it. */
    private record Form(ClusterName marker, String body) {
        static final Form NONE = new Form(null, null);
    }

    private ClusterName stripCookieMarkers(ProxyRequest request) {
        ClusterName marker = null;
        List<String> cookies = request.headers().getAll("Cookie");
        if (cookies.isEmpty()) {
            return null;
        }
        request.headers().remove("Cookie");
        for (String cookie : cookies) {
            Markers.Stripped stripped = Markers.stripCookieHeader(cookie);
            marker = marker == null ? stripped.marker() : marker;
            request.headers().add("Cookie", stripped.value());
        }
        return marker;
    }

    /**
     * Buffers the form body of a small token request, and while draining that of a revocation, introspection or logout request,
     * for the hold (R-PRX-20), and that of a request to the SAML endpoint, to route a {@code LogoutResponse} (D-182);
     * every other body streams untouched (R-PRX-16).
     */
    private Future<Form> readForm(ProxyRequest request, boolean draining) {
        String contentType = request.headers().get("Content-Type");
        String length = request.headers().get("Content-Length");
        String path = pathOf(request.getURI());
        boolean token = TOKEN_PATH.matcher(path).matches();
        if (request.getMethod() != HttpMethod.POST || !(token || draining && (HOLD_FORM_PATH.matcher(path).matches() || Routing.isSamlEndpoint(path)))
                || contentType == null || !contentType.regionMatches(true, 0, FORM, 0, FORM.length()) || request.getBody() == null) {
            return Future.succeededFuture(Form.NONE);
        }
        long limit = config.tokenBodyLimit().asLongValue();
        if (length != null) {
            long size;
            try {
                size = Long.parseLong(length.trim());
            } catch (NumberFormatException e) {
                return Future.succeededFuture(Form.NONE);
            }
            if (size < 0 || size > limit) {
                return Future.succeededFuture(Form.NONE);
            }
        }
        // without a length (HTTP/2, chunked HTTP/1.1) the limit applies to what arrives (R-PRX-103, D-274)
        ReadStream<Buffer> source = request.getBody().stream();
        var buffer = Buffer.buffer();
        var done = Promise.<Buffer>promise();
        source.handler(chunk -> {
            buffer.appendBuffer(chunk);
            if (buffer.length() > limit) {
                source.pause();
                done.tryComplete(null);
            }
        }).endHandler(v -> done.tryComplete(buffer)).exceptionHandler(done::tryFail).resume();
        return done.future().map(body -> {
            if (body == null) {
                request.setBody(Body.body(new ReplayStream(buffer, source), -1));
                return Form.NONE;
            }
            request.headers().remove("Transfer-Encoding");
            request.proxiedRequest().headers().remove("Transfer-Encoding");
            String text = body.toString(StandardCharsets.UTF_8);
            Markers.Stripped stripped = token ? Markers.stripTokenBody(text) : null;
            if (stripped == null || stripped.marker() == null) {
                request.setBody(Body.body(body));
                return new Form(null, text);
            }
            request.setBody(Body.body(Buffer.buffer(stripped.value(), "UTF-8")));
            return new Form(stripped.marker(), stripped.value());
        });
    }

    /** A stream that delivers what was read, then the rest of the source, which stays paused until the first {@code resume}. */
    private static final class ReplayStream implements ReadStream<Buffer> {
        private final ReadStream<Buffer> source;
        private Buffer prefix;
        private Handler<Buffer> handler;
        private Handler<Void> end;
        private Handler<Throwable> exception;
        private boolean attached;

        ReplayStream(Buffer prefix, ReadStream<Buffer> source) {
            this.prefix = prefix;
            this.source = source;
        }

        @Override
        public ReadStream<Buffer> exceptionHandler(Handler<Throwable> handler) {
            exception = handler;
            return this;
        }

        @Override
        public ReadStream<Buffer> handler(Handler<Buffer> handler) {
            this.handler = handler;
            return this;
        }

        @Override
        public ReadStream<Buffer> endHandler(Handler<Void> handler) {
            end = handler;
            return this;
        }

        @Override
        public ReadStream<Buffer> pause() {
            source.pause();
            return this;
        }

        @Override
        public ReadStream<Buffer> resume() {
            if (!attached) {
                attached = true;
                source.handler(handler).endHandler(end).exceptionHandler(exception);
                if (handler != null) {
                    handler.handle(prefix);
                }
                prefix = null;
            }
            source.resume();
            return this;
        }

        @Override
        public ReadStream<Buffer> fetch(long amount) {
            return resume();
        }
    }

    /** Whether a query or a form body names the parameter, with any value. */
    static boolean hasParameter(String encoded, String name) {
        if (encoded == null) {
            return false;
        }
        for (String pair : encoded.split("&")) {
            int equals = pair.indexOf('=');
            try {
                if (URLDecoder.decode(equals < 0 ? pair : pair.substring(0, equals), StandardCharsets.UTF_8).equals(name)) {
                    return true;
                }
            } catch (IllegalArgumentException e) {
                // a malformed escape names no parameter
            }
        }
        return false;
    }

    private static String pathOf(String uri) {
        int end = uri.indexOf('?');
        return end < 0 ? uri : uri.substring(0, end);
    }

    private static String queryOf(String uri) {
        int start = uri.indexOf('?');
        return start < 0 ? null : uri.substring(start + 1);
    }

    private void markResponse(ProxyContext context) {
        ProxySnapshot snapshot = context.get(SNAPSHOT_KEY, ProxySnapshot.class);
        if (snapshot != null && snapshot.captureState() == CaptureState.SLEEPING) {
            return;
        }
        ProxyResponse response = context.response();
        ClusterName upstream = context.get(CLUSTER_KEY, ClusterName.class);
        List<String> cookies = response.headers().getAll("Set-Cookie");
        if (!cookies.isEmpty()) {
            response.headers().remove("Set-Cookie");
            for (String cookie : cookies) {
                response.headers().add("Set-Cookie", Markers.markSetCookie(cookie, upstream));
            }
        }
        String location = response.headers().get("Location");
        if (location != null && response.getStatusCode() >= 300 && response.getStatusCode() < 400) {
            response.putHeader("Location", Markers.markLocation(location, upstream));
        }
    }

    private void forwardHeaders(ProxyRequest request) {
        HttpServerRequest incoming = request.proxiedRequest();
        HostAndPort authority = incoming.authority();
        if (authority != null) {
            request.setAuthority(authority);
        }
        ForwardedParser.Client client = client(request, incoming);
        for (String name : new ArrayList<>(request.headers().names())) {
            if (name.equalsIgnoreCase("Forwarded") || name.regionMatches(true, 0, "X-Forwarded-", 0, 12)) {
                request.headers().remove(name);
            }
        }
        if (tracing.enabled() && httpTracing) {
            // Vert.x copied the incoming headers; the HTTP tracer injects the outgoing context.
            telemetry.getPropagators().getTextMapPropagator().fields().forEach(request.headers()::remove);
        }
        switch (config.proxyHeaders()) {
            case FORWARDED -> request.putHeader("Forwarded", forwarded(client, incoming, authority));
            case XFORWARDED -> xForwarded(request, client, incoming, authority);
        }
    }

    /** The {@code X-Forwarded-*} form (R-PRX-61, R-PRX-62): the address bare, the port within the host, no {@code -Port} or {@code -Ssl}. */
    private static void xForwarded(ProxyRequest request, ForwardedParser.Client client, HttpServerRequest incoming, HostAndPort authority) {
        if (client.address() != null) {
            request.putHeader("X-Forwarded-For", client.address());
        }
        request.putHeader("X-Forwarded-Proto", client.proto() != null ? client.proto() : incoming.isSSL() ? "https" : "http");
        String host = client.host() != null ? client.host() : authority != null ? authority.toString() : null;
        if (host != null) {
            request.putHeader("X-Forwarded-Host", host);
        }
        if (client.prefix() != null) {
            request.putHeader("X-Forwarded-Prefix", "/" + client.prefix());
        }
    }

    /** The client named by a trusted peer's headers, otherwise the peer itself (R-PRX-17, R-PRX-18). */
    private ForwardedParser.Client client(ProxyRequest request, HttpServerRequest incoming) {
        String peer = incoming.remoteAddress() == null ? null : incoming.remoteAddress().host();
        if (peer != null && !trustedProxies.isEmpty() && trustedProxies.contains(peer)) {
            var headers = request.headers();
            var client = switch (config.proxyHeaders()) {
                case FORWARDED -> ForwardedParser.forwarded(headers.getAll("Forwarded"), trustedProxies);
                case XFORWARDED -> ForwardedParser.xForwarded(headers.getAll("X-Forwarded-For"), headers.getAll("X-Forwarded-Proto"),
                        headers.getAll("X-Forwarded-Host"), headers.getAll("X-Forwarded-Port"), headers.getAll("X-Forwarded-Ssl"),
                        headers.getAll("X-Forwarded-Prefix"), trustedProxies);
            };
            if (client.isPresent()) {
                return client.get();
            }
        }
        return new ForwardedParser.Client(peer, null, null);
    }

    private Future<HttpClientRequest> originRequest(ProxyContext context) {
        ClusterName cluster = context.get(CLUSTER_KEY, ClusterName.class);
        URI url = config.clusters().of(cluster).url();
        boolean ssl = "https".equalsIgnoreCase(url.getScheme());
        int port = url.getPort() >= 0 ? url.getPort() : ssl ? 443 : 80;
        return context.client().request(new RequestOptions().setHost(url.getHost()).setPort(port).setSsl(ssl));
    }

    /** Builds the RFC 7239 header; the connection supplies {@code proto} and {@code host} where the client does not name them. */
    private static String forwarded(ForwardedParser.Client client, HttpServerRequest incoming, HostAndPort authority) {
        var value = new StringBuilder();
        String address = client.address();
        if (address != null) {
            value.append("for=").append(quote(address.indexOf(':') >= 0 ? "[" + address + "]" : address)).append(';');
        }
        value.append("proto=").append(client.proto() != null ? client.proto() : incoming.isSSL() ? "https" : "http");
        String host = client.host() != null ? client.host() : authority != null ? authority.toString() : null;
        if (host != null) {
            value.append(";host=").append(quote(host));
        }
        return value.toString();
    }

    private static String quote(String value) {
        return value.matches("[A-Za-z0-9!#$%&'*+.^_`|~-]+") ? value : '"' + value.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }
}
