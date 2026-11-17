// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.InvalidTypeIdException;
import org.jboss.logging.Logger;
import org.keycloak.common.Version;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.ModelException;
import org.keycloak.models.RealmModel;
import org.keycloak.services.resource.RealmResourceProvider;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.WireHeaders;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.SwitchyardConfig;

/**
 * {@code POST /realms/{realm}/switchyard/apply}: applies a batch from the peer cluster in the request's transaction (R-APL-1).
 */
final class ApplyResource implements RealmResourceProvider {

    private static final Logger LOG = Logger.getLogger(ApplyResource.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final KeycloakSession session;
    private final Optional<SwitchyardConfig> config;

    ApplyResource(KeycloakSession session, Optional<SwitchyardConfig> config) {
        this.session = session;
        this.config = config;
    }

    @Override
    public Object getResource() {
        return this;
    }

    @Override
    public void close() {
    }

    @POST
    @Path("apply")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response apply(@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization, byte[] body) {
        if (!authorized(authorization)) {
            return Response.status(Response.Status.UNAUTHORIZED).build();
        }
        return Response.fromResponse(applyBatch(body)).header(WireHeaders.KEYCLOAK_VERSION, Version.VERSION).build();
    }

    private Response applyBatch(byte[] body) {
        session.setAttribute(Switchyard.MIRROR_INBOUND_APPLY, Boolean.TRUE);
        RealmModel realm = session.getContext().getRealm();
        SwitchyardBatch batch;
        try {
            batch = MAPPER.readValue(body, SwitchyardBatch.class);
        } catch (InvalidTypeIdException e) {
            return notApplicable(null, "unknown item type " + e.getTypeId());
        } catch (JsonProcessingException e) {
            return error(400, "invalid_batch", null, "the batch is not valid JSON for the wire contract");
        } catch (IOException e) {
            return error(400, "invalid_batch", null, "the batch cannot be read");
        }
        if (batch.sourceVersion() == null || batch.sourceVersion().isBlank()) {
            return error(400, "invalid_batch", null, "the batch has no sourceVersion");
        }
        if (!realm.getName().equals(batch.realm())) {
            return notApplicable(null, "the batch is for realm " + batch.realm());
        }
        BatchApplier applier = new BatchApplier(session, realm, batch.sourceVersion());
        List<SwitchyardPayload> items = batch.items() == null ? List.of() : batch.items();
        for (int i = 0; i < items.size(); i++) {
            try {
                applier.apply(items.get(i));
            } catch (NotApplicableException | ModelException e) {
                LOG.warnf("Rejected batch %s from %s for realm %s at item %d: %s", batch.batchId(), batch.sourceCluster(), realm.getName(), i,
                        e.getMessage());
                return notApplicable(i, e.getMessage());
            }
        }
        return Response.noContent().build();
    }

    private Response notApplicable(Integer item, String reason) {
        session.getTransactionManager().setRollbackOnly();
        return error(422, "not_applicable", item, reason);
    }

    private static Response error(int status, String error, Integer item, String reason) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error);
        if (item != null) {
            body.put("item", item);
        }
        body.put("reason", reason);
        try {
            return Response.status(status).type(MediaType.APPLICATION_JSON).entity(MAPPER.writeValueAsString(body)).build();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private boolean authorized(String authorization) {
        if (config.isEmpty() || authorization == null) {
            return false;
        }
        byte[] expected = ("Bearer " + config.get().secret()).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expected, authorization.getBytes(StandardCharsets.UTF_8));
    }
}
