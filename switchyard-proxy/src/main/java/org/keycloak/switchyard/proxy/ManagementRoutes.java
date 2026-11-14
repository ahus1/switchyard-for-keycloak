// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.vertx.http.ManagementInterface;
import io.vertx.core.http.HttpHeaders;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.io.IOException;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.SwitchyardBatch;

/** Registers the routes under {@code /q/switchyard/} on the management interface only (C-11). */
@ApplicationScoped
public class ManagementRoutes {

    private static final Logger LOG = Logger.getLogger(ManagementRoutes.class);
    private static final long MAX_BODY_BYTES = 16L * 1024 * 1024;

    @Inject
    BearerAuth auth;

    @Inject
    Ingestion ingestion;

    @Inject
    ObjectMapper mapper;

    void register(@Observes ManagementInterface management) {
        var router = management.router();
        router.route("/q/switchyard/*").handler(this::authenticate);
        router.post("/q/switchyard/events")
                .handler(BodyHandler.create(false).setBodyLimit(MAX_BODY_BYTES))
                .handler(this::ingest);
        // Status and cutover routes are added by later tasks.
    }

    private void authenticate(RoutingContext ctx) {
        if (auth.matches(ctx.request().getHeader(HttpHeaders.AUTHORIZATION))) {
            ctx.next();
        } else {
            ctx.response().setStatusCode(401).putHeader("WWW-Authenticate", "Bearer").end();
        }
    }

    private void ingest(RoutingContext ctx) {
        SwitchyardBatch batch;
        try {
            batch = mapper.readValue(ctx.body().buffer().getBytes(), SwitchyardBatch.class);
        } catch (IOException | RuntimeException e) {
            reject(ctx, "malformed envelope");
            return;
        }
        String problem = validate(batch);
        if (problem != null) {
            reject(ctx, problem);
            return;
        }
        ingestion.ingest(batch).onSuccess(response -> {
            try {
                ctx.response().setStatusCode(202)
                        .putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                        .end(mapper.writeValueAsString(response));
            } catch (JsonProcessingException e) {
                ctx.fail(e);
            }
        }).onFailure(ctx::fail);
    }

    private static String validate(SwitchyardBatch batch) {
        if (batch == null) {
            return "empty envelope";
        }
        if (batch.schemaVersion() != SwitchyardBatch.SCHEMA_VERSION) {
            return "unsupported schemaVersion " + batch.schemaVersion();
        }
        if (batch.batchId() == null) {
            return "missing batchId";
        }
        if (batch.sourceCluster() == null) {
            return "missing sourceCluster";
        }
        if (batch.realm() == null || batch.realm().isBlank()) {
            return "missing realm";
        }
        if (batch.userIds() == null || batch.userIds().contains(null)) {
            return "missing userIds";
        }
        if (batch.items() == null || batch.items().contains(null)) {
            return "missing items";
        }
        return null;
    }

    private static void reject(RoutingContext ctx, String reason) {
        LOG.debugf("Rejected ingestion request: %s", reason);
        ctx.response().setStatusCode(400).putHeader(HttpHeaders.CONTENT_TYPE, "text/plain").end(reason);
    }
}
