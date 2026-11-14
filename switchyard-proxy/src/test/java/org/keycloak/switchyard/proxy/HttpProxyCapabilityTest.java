// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.RequestOptions;
import io.vertx.httpproxy.Body;
import io.vertx.httpproxy.HttpProxy;
import io.vertx.httpproxy.ProxyContext;
import io.vertx.httpproxy.ProxyInterceptor;
import io.vertx.httpproxy.ProxyResponse;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Pins the {@code vertx-http-proxy} capabilities the routing relies on: choosing the origin per request,
 * rewriting request and response headers (including repeated {@code Set-Cookie}) and reading or replacing bodies.
 */
class HttpProxyCapabilityTest {

    private static Vertx vertx;
    private static HttpServer first;
    private static HttpServer second;
    private static HttpServer front;
    private static HttpClient client;

    @BeforeAll
    static void start() throws Exception {
        vertx = Vertx.vertx();
        first = listen(req -> req.body().onSuccess(body -> {
            req.response().putHeader("Set-Cookie", "A=1; Path=/").headers().add("Set-Cookie", "B=2; Secure");
            req.response().end("first saw " + req.getHeader("X-Added") + " " + body.toString());
        }));
        second = listen(req -> req.response().end("second"));
        client = vertx.createHttpClient(new HttpClientOptions());
        HttpProxy proxy = HttpProxy.reverseProxy(client);
        proxy.originRequestProvider((request, httpClient) -> httpClient.request(new RequestOptions()
                .setHost("localhost").setPort("2".equals(request.getHeader("X-Origin")) ? second.actualPort() : first.actualPort())));
        proxy.addInterceptor(new ProxyInterceptor() {
            @Override
            public Future<ProxyResponse> handleProxyRequest(ProxyContext context) {
                context.request().putHeader("X-Added", "yes");
                return readBody(context).compose(buffer -> {
                    context.request().setBody(Body.body(buffer.appendString("!")));
                    return context.sendRequest();
                });
            }

            @Override
            public Future<Void> handleProxyResponse(ProxyContext context) {
                ProxyResponse response = context.response();
                var cookies = response.headers().getAll("Set-Cookie");
                response.headers().remove("Set-Cookie");
                cookies.forEach(cookie -> response.headers().add("Set-Cookie", cookie + "; X"));
                return readResponseBody(response).compose(buffer -> {
                    response.setBody(Body.body(buffer.appendString(" (seen)")));
                    return context.sendResponse();
                });
            }
        });
        front = vertx.createHttpServer().requestHandler(proxy);
        front.listen(0).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private static Future<Buffer> readBody(ProxyContext context) {
        var body = Buffer.buffer();
        var done = io.vertx.core.Promise.<Buffer>promise();
        var stream = context.request().getBody().stream();
        stream.handler(body::appendBuffer).endHandler(v -> done.complete(body)).exceptionHandler(done::fail).resume();
        return done.future();
    }

    private static Future<Buffer> readResponseBody(ProxyResponse response) {
        var body = Buffer.buffer();
        var done = io.vertx.core.Promise.<Buffer>promise();
        response.getBody().stream().handler(body::appendBuffer).endHandler(v -> done.complete(body))
                .exceptionHandler(done::fail).resume();
        return done.future();
    }

    private static HttpServer listen(java.util.function.Consumer<HttpServerRequest> handler) throws Exception {
        return vertx.createHttpServer().requestHandler(handler::accept).listen(0)
                .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @AfterAll
    static void stop() throws Exception {
        CompletableFuture.allOf(front.close().toCompletionStage().toCompletableFuture(),
                first.close().toCompletionStage().toCompletableFuture(),
                second.close().toCompletionStage().toCompletableFuture()).get(10, TimeUnit.SECONDS);
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private HttpResponse<String> post(String origin) throws Exception {
        return java.net.http.HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + front.actualPort() + "/x"))
                        .header("X-Origin", origin).POST(HttpRequest.BodyPublishers.ofString("body")).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void choosesOriginPerRequestAndRewritesHeadersAndBodies() throws Exception {
        HttpResponse<String> one = post("1");
        assertEquals("first saw yes body! (seen)", one.body());
        assertEquals(java.util.List.of("A=1; Path=/; X", "B=2; Secure; X"), one.headers().allValues("Set-Cookie"));
        assertTrue(post("2").body().startsWith("second"));
    }
}
