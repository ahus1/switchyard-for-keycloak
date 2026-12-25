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
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.services.resources.admin.fgap.AdminPermissionEvaluator;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.ResyncRequest;
import org.keycloak.switchyard.spi.SwitchyardMetrics;
import org.keycloak.switchyard.spi.capture.Dispatcher;
import org.keycloak.switchyard.spi.capture.Resync;
import org.keycloak.switchyard.spi.outbox.OutboxAdministration;
import org.keycloak.switchyard.spi.singleuse.SwitchyardSingleUseObjectProviderFactory;
import org.keycloak.switchyard.spi.store.StoreOutboxAdministration;

/**
 * {@code POST /admin/realms/{realm}/switchyard/resync}: records the current state of the named users and sessions in the outbox (R-RSY-1 … R-RSY-4);
 * the proxy's resync of parked keys shares its handling through {@link #handle} (R-RSY-8); {@code outbox} holds the administrator's calls on
 * the outbox (R-APL-33).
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
        return handle(session, realm, dispatcher, maxEntries, body, false);
    }

    /** The administrator's calls on the outbox of the node's cluster (R-APL-33). */
    @Path("outbox")
    public OutboxResource outbox() {
        Optional<OutboxAdministration> outbox = dispatcher.map(current -> new StoreOutboxAdministration(
                keycloakSession -> keycloakSession.getProvider(JpaConnectionProvider.class).getEntityManager(), current.config().cluster(),
                () -> epoch(current.capture().view())));
        return new OutboxResource(session, realm, auth, outbox, dispatcher.map(Dispatcher::metrics).orElse(SwitchyardMetrics.NONE));
    }

    private static String epoch(CaptureRecord view) {
        return view == null ? null : view.recordingEpoch();
    }

    /**
     * Records the current state that the body names in the outbox for the administrator's endpoint, answering {@code 202} with the number of
     * entries (R-RSY-1, D-383), and sends it for the proxy's resync of parked keys (R-RSY-7, R-RSY-8).
     * For the proxy, a request over the maximum answers {@code 400} with the code {@code too_many} and the maximum, so it can send smaller ones (D-228).
     */
    public static Response handle(KeycloakSession session, RealmModel realm, Optional<Dispatcher> dispatcher, int maxEntries, byte[] body, boolean proxy) {
        Resync.Outcome outcome = outcome(session, realm, dispatcher, maxEntries, body, proxy);
        return Response.status(outcome.status()).type(outcome.contentType()).entity(outcome.body()).build();
    }

    static Resync.Outcome outcome(KeycloakSession session, RealmModel realm, Optional<Dispatcher> dispatcher, int maxEntries, byte[] body, boolean proxy) {
        return outcome(session, realm, dispatcher, maxEntries, body, proxy, request -> Resync.record(session, realm,
                Resync.recorder(session, SwitchyardSingleUseObjectProviderFactory.writer(session.getKeycloakSessionFactory())), request));
    }

    /** Records an administrator's validated request in the request's transaction and returns the number of entries. */
    interface Recording {
        int record(ResyncRequest request);
    }

    static Resync.Outcome outcome(KeycloakSession session, RealmModel realm, Optional<Dispatcher> dispatcher, int maxEntries, byte[] body, boolean proxy,
            Recording recording) {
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
        if (proxy && Resync.entries(request) > maxEntries) {
            return json(400, Map.of("error", "too_many", "reason", "the request names " + Resync.entries(request) + " entries, more than the maximum of " + maxEntries,
                    "maxEntries", maxEntries));
        }
        String problem = Resync.validate(request, maxEntries);
        if (problem != null) {
            return error(400, "invalid_request", problem);
        }
        if (proxy) {
            return Resync.send(session, realm, dispatcher.get(), request);
        }
        return json(202, Map.of("recorded", recording.record(request)));
    }

    private static Resync.Outcome error(int status, String error, String reason) {
        return json(status, Map.of("error", error, "reason", reason));
    }

    private static Resync.Outcome json(int status, Map<String, Object> body) {
        try {
            return new Resync.Outcome(status, MediaType.APPLICATION_JSON, MAPPER.writeValueAsString(body));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
