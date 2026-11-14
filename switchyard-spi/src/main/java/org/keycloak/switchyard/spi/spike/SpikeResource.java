// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.spike;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import org.keycloak.models.AuthenticatedClientSessionModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.services.resource.RealmResourceProvider;
import org.keycloak.switchyard.spi.apply.SessionData;
import org.keycloak.switchyard.spi.apply.SessionWriter;
import org.keycloak.util.JsonSerialization;

public final class SpikeResource implements RealmResourceProvider {

    private final KeycloakSession session;
    private final String secret;

    SpikeResource(KeycloakSession session, String secret) {
        this.session = session;
        this.secret = secret;
    }

    @Override
    public Object getResource() {
        return this;
    }

    @Override
    public void close() {
    }

    @GET
    @Path("sessions/{id}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response export(@HeaderParam("Authorization") String authorization, @PathParam("id") String id) throws IOException {
        if (!authorized(authorization)) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        RealmModel realm = session.getContext().getRealm();
        UserSessionModel userSession = session.sessions().getUserSession(realm, id);
        if (userSession == null) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        List<SessionData.ClientSessionData> clientSessions = new ArrayList<>();
        for (AuthenticatedClientSessionModel clientSession : userSession.getAuthenticatedClientSessions().values()) {
            clientSessions.add(new SessionData.ClientSessionData(clientSession.getClient().getClientId(), clientSession.getRedirectUri(),
                    clientSession.getAction(), timestamp(clientSession), new HashMap<>(clientSession.getNotes())));
        }
        SessionData data = new SessionData(userSession.getId(), userSession.getUser().getId(), userSession.getLoginUsername(),
                userSession.getIpAddress(), userSession.getAuthMethod(), userSession.isRememberMe(), userSession.getStarted(),
                userSession.getLastSessionRefresh(), new HashMap<>(userSession.getNotes()), clientSessions);
        Map<String, Object> body = new HashMap<>();
        body.put("session", data);
        body.put("clientSessionStarted", userSession.getAuthenticatedClientSessions().values().stream()
                .collect(java.util.stream.Collectors.toMap(c -> c.getClient().getClientId(), AuthenticatedClientSessionModel::getStarted)));
        return Response.ok(JsonSerialization.writeValueAsString(body)).build();
    }

    @POST
    @Path("sessions")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response importSession(@HeaderParam("Authorization") String authorization, String body) throws IOException {
        if (!authorized(authorization)) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        SessionData data = JsonSerialization.readValue(body, SessionData.class);
        new SessionWriter().create(session, session.getContext().getRealm(), data);
        return Response.noContent().build();
    }

    private boolean authorized(String authorization) {
        if (secret == null || secret.isEmpty() || authorization == null) {
            return false;
        }
        return MessageDigest.isEqual(("Bearer " + secret).getBytes(StandardCharsets.UTF_8), authorization.getBytes(StandardCharsets.UTF_8));
    }

    @SuppressWarnings("removal")
    private static int timestamp(AuthenticatedClientSessionModel clientSession) {
        return clientSession.getTimestamp();
    }
}
