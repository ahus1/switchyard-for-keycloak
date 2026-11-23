// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.PoolOptions;
import java.time.Duration;

/** Builds the HTTP clients to the clusters, whose pooled connections close after a maximum lifetime (R-PRX-48). */
final class HttpClients {

    private HttpClients() {
    }

    /**
     * Vert.x 4.5 has only an idle timeout, so a timer on each new connection shuts it down once its lifetime ends:
     * the connection leaves the pool and closes when its requests in flight have ended, at the latest after {@code grace}.
     */
    static HttpClient create(Vertx vertx, HttpClientOptions options, PoolOptions pool, Duration maxLifetime, Duration grace) {
        long lifetimeMillis = Math.max(1, maxLifetime.toMillis());
        return vertx.httpClientBuilder().with(options).with(pool).withConnectHandler(connection -> {
            long timer = vertx.setTimer(lifetimeMillis, id -> connection.shutdown(Math.max(1, grace.toMillis())));
            connection.closeHandler(v -> vertx.cancelTimer(timer));
        }).build();
    }
}
