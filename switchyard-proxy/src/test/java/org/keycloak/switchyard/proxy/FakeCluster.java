// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;

/** A stub cluster with a capture endpoint like the SPI's (R-WIRE-12) that the test can start late and stop. */
final class FakeCluster {

    private final Vertx vertx;
    private final ClusterName name;
    private final int port;
    private HttpServer server;
    volatile CaptureState state;
    volatile boolean stored;
    volatile boolean acceptsCapture = true;
    final List<CaptureState> posts = new CopyOnWriteArrayList<>();

    FakeCluster(Vertx vertx, ClusterName name, int port, CaptureState state, boolean stored) {
        this.vertx = vertx;
        this.name = name;
        this.port = port;
        this.state = state;
        this.stored = stored;
    }

    void start() throws Exception {
        server = vertx.createHttpServer().requestHandler(request -> {
            if (request.path().equals("/health/ready")) {
                request.response().setStatusCode(503).end();
                return;
            }
            request.body().onSuccess(body -> {
                if (!request.path().equals("/realms/master/switchyard/capture")) {
                    request.response().setStatusCode(404).end();
                    return;
                }
                if (request.method().name().equals("POST")) {
                    CaptureState posted = CaptureState.valueOf(body.toJsonObject().getString("state"));
                    posts.add(posted);
                    if (acceptsCapture) {
                        state = posted;
                        stored = true;
                    }
                }
                String record = stored ? "{\"state\":\"" + state + "\",\"storedAt\":1}" : "{\"state\":\"" + state + "\"}";
                request.response().putHeader("Content-Type", "application/json").end(
                        "{\"cluster\":\"" + name + "\",\"record\":" + record + ",\"stored\":" + stored
                                + (stored ? ",\"ageMillis\":5" : "") + ",\"refreshIntervalMillis\":60000}");
            });
        }).listen(port).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    void stop() throws Exception {
        if (server != null) {
            server.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            server = null;
        }
    }
}
