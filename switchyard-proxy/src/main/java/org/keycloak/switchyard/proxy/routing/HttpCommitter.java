// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.util.Optional;
import java.util.concurrent.CompletionStage;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.PoolOptions;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DecisionAnswer;
import org.keycloak.switchyard.common.RoutingDecision;
import org.keycloak.switchyard.proxy.common.HttpClients;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;

/**
 * Commits, copies, reads and fences routing decisions on the extension's decision route with the shared secret (R-PRX-157, R-PRX-161, R-PRX-163).
 * A stage fails when the outcome is unknown: no answer, or an answer that is neither a stored nor a refused decision.
 * A read is empty only when the extension answers that it stores no decision, never for a cluster without the extension.
 */
public final class HttpCommitter implements DecisionWriter.Committer {

    static final String PATH = "/realms/master/switchyard/decision";
    static final String FENCE = "/fence";

    private final SwitchyardConfig config;
    private final ObjectMapper mapper;
    private final WebClient client;

    public HttpCommitter(Vertx vertx, SwitchyardConfig config, ObjectMapper mapper) {
        this.config = config;
        this.mapper = mapper;
        var options = new WebClientOptions();
        this.client = WebClient.wrap(HttpClients.create(vertx, options, new PoolOptions(), config.connection().maxLifetime(), config.readiness().timeout()),
                options);
    }

    @Override
    public CompletionStage<DecisionAnswer> commit(ClusterName cluster, RoutingDecision decision, DecisionWriter.Site site) {
        Buffer body;
        try {
            body = Buffer.buffer(mapper.writeValueAsBytes(decision));
        } catch (Exception e) {
            return Future.<DecisionAnswer>failedFuture(e).toCompletionStage();
        }
        return client.postAbs(url(cluster)).addQueryParam("site", site.wireValue()).putHeader("Authorization", "Bearer " + config.secret())
                .putHeader("Content-Type", "application/json").timeout(config.readiness().timeout().toMillis()).sendBuffer(body)
                .compose(response -> {
                    if (response.statusCode() == 200 || response.statusCode() == 409) {
                        DecisionAnswer answer = parse(response, DecisionAnswer.class);
                        if (answer != null && answer.outcome() != null) {
                            return Future.succeededFuture(answer);
                        }
                    }
                    return Future.<DecisionAnswer>failedFuture(unexpected(cluster, response));
                }).toCompletionStage();
    }

    @Override
    public CompletionStage<Optional<CaptureRecord>> read(ClusterName cluster) {
        return stored(cluster, client.getAbs(url(cluster)).putHeader("Authorization", "Bearer " + config.secret())
                .timeout(config.readiness().timeout().toMillis()).send());
    }

    @Override
    public CompletionStage<Optional<CaptureRecord>> fence(ClusterName cluster, long generation) {
        return stored(cluster, client.postAbs(url(cluster) + FENCE).addQueryParam("generation", Long.toString(generation))
                .putHeader("Authorization", "Bearer " + config.secret()).timeout(config.readiness().timeout().toMillis()).send());
    }

    private CompletionStage<Optional<CaptureRecord>> stored(ClusterName cluster, Future<HttpResponse<Buffer>> request) {
        return request.compose(response -> {
                    if (response.statusCode() == 200) {
                        CaptureRecord record = parse(response, CaptureRecord.class);
                        if (record != null && record.state() != null) {
                            return Future.succeededFuture(Optional.of(record));
                        }
                    } else if (response.statusCode() == 404 && noDecision(response)) {
                        return Future.succeededFuture(Optional.<CaptureRecord>empty());
                    }
                    return Future.<Optional<CaptureRecord>>failedFuture(unexpected(cluster, response));
                }).toCompletionStage();
    }

    private String url(ClusterName cluster) {
        return config.clusters().of(cluster).url().toString().replaceAll("/+$", "") + PATH;
    }

    private <T> T parse(HttpResponse<Buffer> response, Class<T> type) {
        try {
            return response.body() == null ? null : mapper.readValue(response.body().getBytes(), type);
        } catch (Exception e) {
            return null;
        }
    }

    private boolean noDecision(HttpResponse<Buffer> response) {
        try {
            JsonNode body = response.body() == null ? null : mapper.readTree(response.body().getBytes());
            return body != null && "no_decision".equals(body.path("error").asText());
        } catch (Exception e) {
            return false;
        }
    }

    private static IllegalStateException unexpected(ClusterName cluster, HttpResponse<Buffer> response) {
        return new IllegalStateException("the decision route of " + cluster + " answered HTTP " + response.statusCode());
    }
}
