// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletionStage;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.PoolOptions;
import io.vertx.ext.web.client.HttpRequest;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CutPage;
import org.keycloak.switchyard.common.CutTaken;
import org.keycloak.switchyard.proxy.common.HttpClients;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;

/**
 * The cut routes of the sources for {@link SwitchEntry} (R-PRX-156, R-SPI-93): a take answers its cut, or its refusal with {@code 409}; any other
 * answer, such as the {@code 503} of an unreadable outbox, fails the stage.
 */
public final class CutClient implements SwitchEntry.Sources, AutoCloseable {

    private static final String PATH = "/realms/master/switchyard/cut";

    private final SwitchyardConfig config;
    private final ObjectMapper mapper;
    private final Duration timeout;
    private final WebClient client;

    /** @param timeout how long one call waits for its answer, as long as the entry's deadline, since a large take needs seconds */
    public CutClient(Vertx vertx, SwitchyardConfig config, ObjectMapper mapper, Duration timeout) {
        this.config = config;
        this.mapper = mapper;
        this.timeout = timeout;
        var options = new WebClientOptions();
        this.client = WebClient.wrap(HttpClients.create(vertx, options, new PoolOptions().setHttp1MaxSize(2), config.connection().maxLifetime(), timeout),
                options);
    }

    @Override
    public CompletionStage<CutTaken> take(ClusterName source, String epoch, Long maxBacklog) {
        HttpRequest<Buffer> request = request(client.postAbs(url(source, "")).addQueryParam("epoch", epoch));
        if (maxBacklog != null) {
            request.addQueryParam("maxBacklog", String.valueOf(maxBacklog));
        }
        return request.send().toCompletionStage().thenApply(response -> read(response, CutTaken.class, 200, 409));
    }

    @Override
    public CompletionStage<CutPage> page(ClusterName source, String cutId, String incarnation, String after) {
        HttpRequest<Buffer> request = request(client.getAbs(url(source, "/" + encode(cutId))));
        if (incarnation != null) {
            request.addQueryParam("incarnation", incarnation);
        }
        if (after != null) {
            request.addQueryParam("after", after);
        }
        return request.send().toCompletionStage().thenApply(response -> read(response, CutPage.class, 200));
    }

    @Override
    public CompletionStage<Void> close(ClusterName source, String cutId, boolean complete) {
        return request(client.postAbs(url(source, "/" + encode(cutId))).addQueryParam("outcome", complete ? "complete" : "invalidate")).send()
                .toCompletionStage().thenApply(response -> {
                    if (response.statusCode() != 204) {
                        throw new IllegalStateException("cluster " + source + " answered the close of the cut with HTTP " + response.statusCode());
                    }
                    return null;
                });
    }

    @Override
    public void close() {
        client.close();
    }

    private HttpRequest<Buffer> request(HttpRequest<Buffer> request) {
        return request.putHeader("Authorization", "Bearer " + config.secret()).timeout(timeout.toMillis());
    }

    private String url(ClusterName source, String suffix) {
        return config.clusters().of(source).url().toString().replaceAll("/+$", "") + PATH + suffix;
    }

    private <T> T read(HttpResponse<Buffer> response, Class<T> type, int... accepted) {
        for (int status : accepted) {
            if (response.statusCode() == status) {
                try {
                    return mapper.readValue(response.body().getBytes(), type);
                } catch (Exception e) {
                    throw new IllegalStateException("cannot read the answer of the cut route", e);
                }
            }
        }
        throw new IllegalStateException("the cut route answered HTTP " + response.statusCode());
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
