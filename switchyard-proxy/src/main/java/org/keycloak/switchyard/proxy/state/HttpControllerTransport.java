// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.RequestOptions;
import org.keycloak.switchyard.proxy.common.HttpClients;

/**
 * The proxy's HTTP transport to the controller (feature 027): each call is a JSON {@code POST} to {@code controller-url} plus the path, with the shared secret
 * as a bearer token, as the delivery to the clusters sends it.
 * An {@code https} URL is verified against the JVM's trust store and host name, and redirects are not followed.
 * A call ends with its reply, a failure to connect within the connect timeout, no complete reply within the response timeout, or its cancellation, which resets
 * the request; an operation settles exactly once and never later than that.
 * The secret is only sent in the header and never appears in an error.
 * Nothing creates it yet; the controller's routes and the activation come in T-339.
 */
public final class HttpControllerTransport implements ControllerClient.Transport, AutoCloseable {

    /** The largest reply the proxy reads; the desired state carries the rules, which are small. */
    static final int MAX_REPLY_BYTES = 8 * 1024 * 1024;
    /** The client sizes its pool by the larger of the HTTP/1.1 and HTTP/2 limits, so both are set high: the proxy's hold limits bound the calls, and none may wait behind the poll. */
    private static final int CONNECTIONS = 1 << 15;

    private final Vertx vertx;
    private final HttpClient client;
    private final String baseUrl;
    private final String authorization;

    public HttpControllerTransport(Vertx vertx, URI controllerUrl, String secret, Duration maxConnectionLifetime, Duration lifetimeGrace) {
        this(vertx, controllerUrl, secret, maxConnectionLifetime, lifetimeGrace, options -> {
        });
    }

    /** As above, with {@code customize} applied to the client's options, for the trust of a controller certificate. */
    HttpControllerTransport(Vertx vertx, URI controllerUrl, String secret, Duration maxConnectionLifetime, Duration lifetimeGrace,
            java.util.function.Consumer<HttpClientOptions> customize) {
        this.vertx = Objects.requireNonNull(vertx);
        String scheme = controllerUrl.getScheme() == null ? "" : controllerUrl.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https") || controllerUrl.getHost() == null) {
            throw new IllegalArgumentException("the controller URL must be an http or https URL with a host");
        }
        this.baseUrl = controllerUrl.toString().replaceAll("/+$", "");
        this.authorization = "Bearer " + Objects.requireNonNull(secret);
        // HTTP/2 multiplexes the long poll and the hold calls over one connection: https negotiates it by ALPN and cleartext http upgrades to it (h2c),
        // and a controller that offers only HTTP/1.1 is used over a pool that leaves no call waiting behind the poll.
        HttpClientOptions options = new HttpClientOptions().setVerifyHost(true).setProtocolVersion(HttpVersion.HTTP_2).setUseAlpn(scheme.equals("https"))
                .setHttp2ClearTextUpgrade(true);
        customize.accept(options);
        this.client = HttpClients.create(vertx, options, new PoolOptions().setHttp1MaxSize(CONNECTIONS).setHttp2MaxSize(CONNECTIONS), maxConnectionLifetime, lifetimeGrace);
    }

    @Override
    public ControllerClient.Operation post(String path, String body, Duration connectTimeout, Duration responseTimeout) {
        return new Call(path, body, Map.of(), connectTimeout, responseTimeout);
    }

    @Override
    public ControllerClient.Operation post(String path, String body, Map<String, String> headers, Duration connectTimeout, Duration responseTimeout) {
        return new Call(path, body, headers, connectTimeout, responseTimeout);
    }

    @Override
    public void close() {
        client.close();
    }

    private final class Call implements ControllerClient.Operation {
        private final CompletableFuture<ControllerClient.Reply> result = new CompletableFuture<>();
        private final AtomicBoolean done = new AtomicBoolean();
        private volatile HttpClientRequest request;
        private volatile long timer = -1;

        Call(String path, String body, Map<String, String> headers, Duration connectTimeout, Duration responseTimeout) {
            try {
                timer = vertx.setTimer(Math.max(1, responseTimeout.toMillis()), id -> end(null, new TimeoutException("no reply from the controller")));
                RequestOptions options = new RequestOptions().setAbsoluteURI(baseUrl + path).setMethod(HttpMethod.POST)
                        .setConnectTimeout(Math.max(1, connectTimeout.toMillis())).setFollowRedirects(false);
                client.request(options).onSuccess(req -> {
                    request = req;
                    if (done.get()) {
                        req.reset();
                        return;
                    }
                    req.putHeader("Authorization", authorization).putHeader("Content-Type", "application/json");
                    headers.forEach((name, value) -> {
                        if (!name.equalsIgnoreCase("Authorization")) {
                            req.putHeader(name, value);
                        }
                    });
                    req.send(Buffer.buffer(body)).onSuccess(response -> {
                        String length = response.getHeader("Content-Length");
                        if (tooLarge(length)) {
                            end(null, new IllegalStateException("the reply is too large"));
                            return;
                        }
                        Buffer received = Buffer.buffer();
                        response.handler(chunk -> {
                            if (done.get()) {
                                return;
                            }
                            if (received.length() + (long) chunk.length() > MAX_REPLY_BYTES) {
                                end(null, new IllegalStateException("the reply is too large"));
                            } else {
                                received.appendBuffer(chunk);
                            }
                        });
                        response.exceptionHandler(e -> end(null, e));
                        response.endHandler(v -> end(new ControllerClient.Reply(response.statusCode(), received.toString()), null));
                    }).onFailure(e -> end(null, e));
                }).onFailure(e -> end(null, e));
            } catch (RuntimeException e) {
                end(null, e);
            }
        }

        private boolean tooLarge(String length) {
            try {
                return length != null && Long.parseLong(length.strip()) > MAX_REPLY_BYTES;
            } catch (NumberFormatException e) {
                return false;
            }
        }

        private void end(ControllerClient.Reply reply, Throwable error) {
            if (!done.compareAndSet(false, true)) {
                return;
            }
            if (timer >= 0) {
                vertx.cancelTimer(timer);
            }
            HttpClientRequest r = request;
            if (r != null && error != null) {
                r.reset();
            }
            if (error != null) {
                result.completeExceptionally(error);
            } else {
                result.complete(reply);
            }
        }

        @Override
        public CompletionStage<ControllerClient.Reply> result() {
            return result;
        }

        @Override
        public void cancel() {
            end(null, new CancellationException("cancelled"));
        }
    }
}
