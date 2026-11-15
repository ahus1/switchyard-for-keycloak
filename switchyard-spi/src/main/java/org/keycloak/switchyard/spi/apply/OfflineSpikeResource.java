// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Optional;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.services.resource.RealmResourceProvider;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.SwitchyardConfig;
import org.keycloak.switchyard.spi.capture.SnapshotReader;

/**
 * Temporary endpoint for the offline session spike (T-20): exports an offline session and writes one through {@link SessionWriter}.
 * T-25 removes it.
 */
final class OfflineSpikeResource implements RealmResourceProvider {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final KeycloakSession session;
    private final Optional<SwitchyardConfig> config;

    OfflineSpikeResource(KeycloakSession session, Optional<SwitchyardConfig> config) {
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

    @GET
    @Path("offline-sessions/{id}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response export(@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization, @PathParam("id") String id) throws IOException {
        if (!authorized(authorization)) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        UserSessionModel userSession = session.sessions().getOfflineUserSession(session.getContext().getRealm(), id);
        if (userSession == null) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        return Response.ok(MAPPER.writeValueAsString(SnapshotReader.session(userSession))).build();
    }

    @POST
    @Path("offline-sessions")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response write(@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization, String body) throws IOException {
        if (!authorized(authorization)) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        session.setAttribute(Switchyard.MIRROR_INBOUND_APPLY, Boolean.TRUE);
        RealmModel realm = session.getContext().getRealm();
        SessionSync data = MAPPER.readValue(body, SessionSync.class);
        SessionWriter writer = new SessionWriter();
        UserSessionModel existing = session.sessions().getOfflineUserSession(realm, data.sessionId());
        if (existing == null) {
            writer.create(session, realm, data, true);
        } else {
            writer.update(session, realm, existing, data);
        }
        return Response.noContent().build();
    }

    private boolean authorized(String authorization) {
        if (config.isEmpty() || authorization == null) {
            return false;
        }
        byte[] expected = ("Bearer " + config.get().secret()).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expected, authorization.getBytes(StandardCharsets.UTF_8));
    }
}
