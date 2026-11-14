// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.HostAndPort;
import io.vertx.ext.web.Router;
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
import java.util.ArrayList;
import org.keycloak.switchyard.common.ClusterName;

/**
 * The public reverse proxy on the main HTTP server (R-PRX-1, R-PRX-2, R-PRX-8, R-PRX-9, R-PRX-14, R-PRX-16).
 * Bodies stream through; the origin request is created asynchronously, so no thread waits for an upstream.
 */
@ApplicationScoped
public class PublicRoutes {

    private static final String CLUSTER_KEY = "switchyard.cluster";
    private static final int MAX_POOL_SIZE = 256;

    @Inject
    Vertx vertx;

    @Inject
    SwitchyardConfig config;

    @Inject
    ModeStore modes;

    private HttpClient client;

    void register(@Observes Router router) {
        client = vertx.createHttpClient(new HttpClientOptions().setMaxPoolSize(MAX_POOL_SIZE));
        HttpProxy proxy = HttpProxy.reverseProxy(client);
        proxy.origin(this::originRequest);
        proxy.addInterceptor(new ProxyInterceptor() {
            @Override
            public Future<ProxyResponse> handleProxyRequest(ProxyContext context) {
                prepare(context);
                return context.sendRequest();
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

    private void prepare(ProxyContext context) {
        ProxyRequest request = context.request();
        Mode mode = modes.current();
        context.set(CLUSTER_KEY, Routing.route(mode, request));
        HttpServerRequest incoming = request.proxiedRequest();
        HostAndPort authority = incoming.authority();
        if (authority != null) {
            request.setAuthority(authority);
        }
        for (String name : new ArrayList<>(request.headers().names())) {
            if (name.equalsIgnoreCase("Forwarded") || name.regionMatches(true, 0, "X-Forwarded-", 0, 12)) {
                request.headers().remove(name);
            }
        }
        request.putHeader("Forwarded", forwarded(incoming, authority));
    }

    private Future<HttpClientRequest> originRequest(ProxyContext context) {
        ClusterName cluster = context.get(CLUSTER_KEY, ClusterName.class);
        URI url = config.clusters().of(cluster).url();
        boolean ssl = "https".equalsIgnoreCase(url.getScheme());
        int port = url.getPort() >= 0 ? url.getPort() : ssl ? 443 : 80;
        return context.client().request(new RequestOptions().setHost(url.getHost()).setPort(port).setSsl(ssl));
    }

    /** Builds the RFC 7239 header from the client connection. */
    private static String forwarded(HttpServerRequest incoming, HostAndPort authority) {
        var value = new StringBuilder();
        if (incoming.remoteAddress() != null && incoming.remoteAddress().host() != null) {
            String address = incoming.remoteAddress().host();
            value.append("for=").append(quote(address.indexOf(':') >= 0 ? "[" + address + "]" : address)).append(';');
        }
        value.append("proto=").append(incoming.isSSL() ? "https" : "http");
        if (authority != null) {
            value.append(";host=").append(quote(authority.toString()));
        }
        return value.toString();
    }

    private static String quote(String value) {
        return value.matches("[A-Za-z0-9!#$%&'*+.^_`|~-]+") ? value : '"' + value.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }
}
