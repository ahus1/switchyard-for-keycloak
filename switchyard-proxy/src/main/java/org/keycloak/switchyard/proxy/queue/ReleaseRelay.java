// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.PoolOptions;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.keycloak.switchyard.common.Release;
import org.keycloak.switchyard.proxy.common.HttpClients;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;

/**
 * Passes a source's release of retired obligations to the other cluster's extension with the shared secret, and stores nothing: the source keeps the release
 * until the answer says that the other cluster acknowledged it (R-PRX-165, R-SPI-125).
 */
@ApplicationScoped
public class ReleaseRelay {

    private final SwitchyardConfig config;
    private final ObjectMapper mapper;
    private final WebClient client;

    @Inject
    public ReleaseRelay(Vertx vertx, SwitchyardConfig config, ObjectMapper mapper) {
        this.config = config;
        this.mapper = mapper;
        var options = new WebClientOptions();
        this.client = WebClient.wrap(HttpClients.create(vertx, options, new PoolOptions(), config.connection().maxLifetime(), config.delivery().requestTimeout()),
                options);
    }

    @PreDestroy
    public void close() {
        client.close();
    }

    /** Completes with the other cluster's status, or fails when it gave no answer within the request timeout. */
    public Future<Integer> pass(Release release) {
        try {
            String realm = URLEncoder.encode(release.realm(), StandardCharsets.UTF_8).replace("+", "%20");
            String url = config.clusters().of(release.source().peer()).url().toString().replaceAll("/+$", "") + "/realms/" + realm + "/switchyard/releases";
            return client.postAbs(url)
                    .putHeader("Authorization", "Bearer " + config.secret())
                    .putHeader("Content-Type", "application/json")
                    .timeout(config.delivery().requestTimeout().toMillis())
                    .sendBuffer(Buffer.buffer(mapper.writeValueAsBytes(release)))
                    .map(response -> response.statusCode());
        } catch (Exception e) {
            return Future.failedFuture(e);
        }
    }
}
