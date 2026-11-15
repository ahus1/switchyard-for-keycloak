// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.HostAndPort;
import io.vertx.ext.web.Router;
import io.vertx.httpproxy.Body;
import io.vertx.httpproxy.HttpProxy;
import io.vertx.httpproxy.ProxyContext;
import io.vertx.httpproxy.ProxyInterceptor;
import io.vertx.httpproxy.ProxyRequest;
import io.vertx.httpproxy.ProxyResponse;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.keycloak.switchyard.common.ClusterName;

/**
 * The public reverse proxy on the main HTTP server (R-PRX-1, R-PRX-2, R-PRX-8, R-PRX-9, R-PRX-14, R-PRX-16, R-PRX-17, R-PRX-18).
 * Bodies stream through, except small token request forms (R-PRX-6); the origin request is created asynchronously, so no thread waits for an upstream.
 */
@ApplicationScoped
public class PublicRoutes {

    private static final String CLUSTER_KEY = "switchyard.cluster";
    private static final int MAX_POOL_SIZE = 256;
    private static final String FORM = "application/x-www-form-urlencoded";
    private static final Pattern TOKEN_PATH = Pattern.compile("/realms/[^/]+/protocol/openid-connect/token");

    @Inject
    Vertx vertx;

    @Inject
    SwitchyardConfig config;

    @Inject
    ModeStore modes;

    private HttpClient client;
    private TrustedProxies trustedProxies = TrustedProxies.NONE;

    void register(@Observes Router router) {
        trustedProxies = TrustedProxies.parse(config.trustedProxies().orElse(List.of()));
        client = vertx.createHttpClient(new HttpClientOptions().setMaxPoolSize(MAX_POOL_SIZE));
        HttpProxy proxy = HttpProxy.reverseProxy(client);
        proxy.origin(this::originRequest);
        proxy.addInterceptor(new ProxyInterceptor() {
            @Override
            public Future<ProxyResponse> handleProxyRequest(ProxyContext context) {
                return prepare(context).compose(v -> context.sendRequest());
            }

            @Override
            public Future<Void> handleProxyResponse(ProxyContext context) {
                markResponse(context);
                return context.sendResponse();
            }
        });
        router.routeWithRegex("/realms/[^/]+/switchyard(?:/.*)?")
                .handler(ctx -> ctx.response().setStatusCode(404).end());
        router.route().handler(ctx -> proxy.handle(ctx.request()));
    }

    @PreDestroy
    void close() {
        if (client != null) {
            client.close();
        }
    }

    private Future<Void> prepare(ProxyContext context) {
        ProxyRequest request = context.request();
        Mode mode = modes.current();
        ClusterName cookieMarker = stripCookieMarkers(request);
        return stripCodeMarker(request).map(codeMarker -> {
            context.set(CLUSTER_KEY, Routing.route(mode, pathOf(request.getURI()), cookieMarker, codeMarker));
            forwardHeaders(request);
            return null;
        });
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

    /** Buffers the form body of a small token request; every other body streams untouched (R-PRX-16). */
    private Future<ClusterName> stripCodeMarker(ProxyRequest request) {
        String contentType = request.headers().get("Content-Type");
        String length = request.headers().get("Content-Length");
        if (request.getMethod() != HttpMethod.POST || !TOKEN_PATH.matcher(pathOf(request.getURI())).matches()
                || contentType == null || !contentType.regionMatches(true, 0, FORM, 0, FORM.length()) || length == null) {
            return Future.succeededFuture(null);
        }
        long size;
        try {
            size = Long.parseLong(length.trim());
        } catch (NumberFormatException e) {
            return Future.succeededFuture(null);
        }
        if (size < 0 || size > config.tokenBodyLimit().asLongValue()) {
            return Future.succeededFuture(null);
        }
        var buffer = Buffer.buffer();
        var done = Promise.<Buffer>promise();
        request.getBody().stream().handler(buffer::appendBuffer).endHandler(v -> done.tryComplete(buffer))
                .exceptionHandler(done::tryFail).resume();
        return done.future().map(body -> {
            Markers.Stripped stripped = Markers.stripTokenBody(body.toString(StandardCharsets.UTF_8));
            if (stripped == null || stripped.marker() == null) {
                request.setBody(Body.body(body));
                return null;
            }
            request.setBody(Body.body(Buffer.buffer(stripped.value(), "UTF-8")));
            return stripped.marker();
        });
    }

    private static String pathOf(String uri) {
        int end = uri.indexOf('?');
        return end < 0 ? uri : uri.substring(0, end);
    }

    private void markResponse(ProxyContext context) {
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
        request.putHeader("Forwarded", forwarded(client, incoming, authority));
    }

    /** The client named by a trusted peer's headers, otherwise the peer itself (R-PRX-17, R-PRX-18). */
    private ForwardedParser.Client client(ProxyRequest request, HttpServerRequest incoming) {
        String peer = incoming.remoteAddress() == null ? null : incoming.remoteAddress().host();
        if (peer != null && !trustedProxies.isEmpty() && trustedProxies.contains(peer)) {
            var headers = request.headers();
            var client = switch (config.trustedProxyHeaders()) {
                case FORWARDED -> ForwardedParser.forwarded(headers.getAll("Forwarded"), trustedProxies);
                case XFORWARDED -> ForwardedParser.xForwarded(headers.getAll("X-Forwarded-For"), headers.getAll("X-Forwarded-Proto"),
                        headers.getAll("X-Forwarded-Host"), trustedProxies);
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
