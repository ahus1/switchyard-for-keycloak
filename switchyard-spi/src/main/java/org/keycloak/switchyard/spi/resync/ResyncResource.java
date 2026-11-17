// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.resync;

import java.io.IOException;
import java.util.Map;
import java.util.Optional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.services.resources.admin.fgap.AdminPermissionEvaluator;
import org.keycloak.switchyard.common.ResyncRequest;
import org.keycloak.switchyard.spi.capture.Dispatcher;
import org.keycloak.switchyard.spi.capture.Resync;

/**
 * {@code POST /admin/realms/{realm}/switchyard/resync}: sends the current state of the named users and sessions (R-RSY-1 … R-RSY-4).
 */
public final class ResyncResource {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final KeycloakSession session;
    private final RealmModel realm;
    private final AdminPermissionEvaluator auth;
    private final Optional<Dispatcher> dispatcher;
    private final int maxEntries;

    ResyncResource(KeycloakSession session, RealmModel realm, AdminPermissionEvaluator auth, Optional<Dispatcher> dispatcher, int maxEntries) {
        this.session = session;
        this.realm = realm;
        this.auth = auth;
        this.dispatcher = dispatcher;
        this.maxEntries = maxEntries;
    }

    @POST
    @Path("resync")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response resync(byte[] body) {
        auth.users().requireManage();
        if (dispatcher.isEmpty()) {
            return error(503, "not_configured", "switchyard is not configured on this node");
        }
        if (!dispatcher.get().recording()) {
            return error(409, "sleeping", "switchyard sleeps on this node and sends no batches");
        }
        ResyncRequest request;
        try {
            request = MAPPER.readValue(body, ResyncRequest.class);
        } catch (IOException e) {
            return error(400, "invalid_request", "the request is not valid JSON for a resync");
        }
        String problem = Resync.validate(request, maxEntries);
        if (problem != null) {
            return error(400, "invalid_request", problem);
        }
        Resync.Outcome outcome = Resync.send(session, realm, dispatcher.get(), request);
        return Response.status(outcome.status()).type(outcome.contentType()).entity(outcome.body()).build();
    }

    private static Response error(int status, String error, String reason) {
        try {
            return Response.status(status).type(MediaType.APPLICATION_JSON)
                    .entity(MAPPER.writeValueAsString(Map.of("error", error, "reason", reason))).build();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
