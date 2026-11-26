// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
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
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import org.jboss.logging.Logger;
import org.keycloak.Config;
import org.keycloak.common.Version;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.ModelException;
import org.keycloak.models.RealmModel;
import org.keycloak.services.resource.RealmResourceProvider;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.LogValues;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.WireHeaders;
import org.keycloak.switchyard.spi.RateLimit;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.capture.CaptureContext;
import org.keycloak.switchyard.spi.SwitchyardConfig;
import org.keycloak.switchyard.spi.SwitchyardMetrics;
import org.keycloak.switchyard.spi.capture.Dispatcher;
import org.keycloak.switchyard.spi.ItemCipher;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.spi.capture.Tracing;
import org.keycloak.switchyard.spi.resync.ResyncResource;

/**
 * {@code POST /realms/{realm}/switchyard/apply}: applies a batch from the peer cluster in the request's transaction (R-APL-1);
 * {@code GET} and {@code POST /realms/master/switchyard/capture}: reports and stores the cluster's capture state (R-CAP-1, R-CAP-5, D-73);
 * {@code GET /realms/master/switchyard/preflight}: reports the facts that the cluster's database holds (R-PRE-8, D-172);
 * {@code POST /realms/{realm}/switchyard/resync}: the proxy's resync of parked keys (R-RSY-8).
 */
final class ApplyResource implements RealmResourceProvider {

    private static final Logger LOG = Logger.getLogger(ApplyResource.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final RateLimit FAILED_AUTHENTICATIONS = new RateLimit(Duration.ofMinutes(1), Clock.systemUTC());

    private final KeycloakSession session;
    private final Optional<SwitchyardConfig> config;
    private final Optional<Dispatcher> dispatcher;

    ApplyResource(KeycloakSession session, Optional<SwitchyardConfig> config, Optional<Dispatcher> dispatcher) {
        this.session = session;
        this.config = config;
        this.dispatcher = dispatcher;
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
        if (!authorized("apply", authorization)) {
            return Response.status(Response.Status.UNAUTHORIZED).build();
        }
        // R-TRC-3: a child of the span that Keycloak's HTTP server continued from the delivery
        Span span = Tracing.startApply(session);
        try (Scope ignored = span.makeCurrent()) {
            Response response = applyBatch(body);
            metrics().applied(response.getStatus());
            Tracing.outcome(span, switch (response.getStatus()) {
                case 204 -> "applied";
                case 422 -> "not_applicable";
                default -> "invalid";
            });
            return versioned(response);
        } finally {
            span.end();
        }
    }

    /** The proxy's resync of parked keys, with the body and handling of the administrator's resync (R-RSY-8, R-RSY-7). */
    @POST
    @Path("resync")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response resync(@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization, byte[] body) {
        if (!authorized("resync", authorization)) {
            return Response.status(Response.Status.UNAUTHORIZED).build();
        }
        int maxEntries = config.map(SwitchyardConfig::resyncMaxEntries).orElse(SwitchyardConfig.DEFAULT_RESYNC_MAX_ENTRIES);
        return versioned(ResyncResource.handle(session, session.getContext().getRealm(), dispatcher, maxEntries, body, true));
    }

    @GET
    @Path("capture")
    @Produces(MediaType.APPLICATION_JSON)
    public Response capture(@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization) {
        if (!Config.getAdminRealm().equals(session.getContext().getRealm().getName())) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        if (!authorized("capture", authorization) || dispatcher.isEmpty()) {
            return Response.status(Response.Status.UNAUTHORIZED).build();
        }
        return versioned(json(200, dispatcher.get().capture().report()));
    }

    /** The body names the state to store, for example {@code {"state":"RECORDING"}}. */
    @POST
    @Path("capture")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response capture(@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization, byte[] body) {
        if (!Config.getAdminRealm().equals(session.getContext().getRealm().getName())) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        if (!authorized("capture", authorization) || dispatcher.isEmpty()) {
            return Response.status(Response.Status.UNAUTHORIZED).build();
        }
        CaptureState state;
        try {
            state = CaptureState.valueOf(MAPPER.readTree(body).path("state").asText());
        } catch (IOException | RuntimeException e) {
            return error(400, "invalid_request", null, "the body must name the state, SLEEPING or RECORDING");
        }
        return versioned(json(200, dispatcher.get().capture().store(session, state)));
    }

    @GET
    @Path("preflight")
    @Produces(MediaType.APPLICATION_JSON)
    public Response preflight(@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization) {
        if (!Config.getAdminRealm().equals(session.getContext().getRealm().getName())) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        if (!authorized("preflight", authorization)) {
            return Response.status(Response.Status.UNAUTHORIZED).build();
        }
        // read-only: nothing that the read touches may commit
        session.getTransactionManager().setRollbackOnly();
        return versioned(json(200, DatabaseFactsReader.read(session)));
    }

    private Response applyBatch(byte[] body) {
        session.setAttribute(Switchyard.MIRROR_INBOUND_APPLY, Boolean.TRUE);
        CaptureContext.applying(session);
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
        List<SwitchyardItem> sealed = batch.items() == null ? List.of() : batch.items();
        Tracing.describe(Span.current(), batch.batchId(), realm.getName(), batch.sourceCluster(), config.map(SwitchyardConfig::cluster).orElse(null),
                batch.sourceVersion(), sealed, !Boolean.TRUE.equals(batch.unguarded()));
        // R-APL-22, R-APL-23: every item opens before any applies, so a batch from another key changes nothing
        ItemCipher cipher = dispatcher.map(Dispatcher::cipher).orElseGet(() -> new ItemCipher(config.get().encryptionKey()));
        List<SwitchyardPayload> items = new ArrayList<>(sealed.size());
        for (int i = 0; i < sealed.size(); i++) {
            try {
                items.add(cipher.open(batch, sealed.get(i)));
            } catch (ItemCipher.UnknownTypeException e) {
                return notApplicable(i, e.getMessage());
            } catch (ItemCipher.AuthenticationException e) {
                LOG.warnf("Rejected batch %s from %s for realm %s with keyId %s at item %d: %s", batch.batchId(), batch.sourceCluster(),
                        realm.getName(), batch.keyId(), i, e.getMessage());
                return notApplicable(i, "keyId " + batch.keyId() + ": " + e.getMessage());
            }
        }
        BatchApplier applier = new BatchApplier(session, realm, batch.sourceVersion(), metrics());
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

    private SwitchyardMetrics metrics() {
        return dispatcher.map(Dispatcher::metrics).orElse(SwitchyardMetrics.NONE);
    }

    private Response notApplicable(Integer item, String reason) {
        session.getTransactionManager().setRollbackOnly();
        return error(422, "not_applicable", item, reason);
    }

    // R-WIRE-6, R-STA-6
    private static Response versioned(Response response) {
        return Response.fromResponse(response).header(WireHeaders.KEYCLOAK_VERSION, Version.VERSION)
                .header(WireHeaders.SWITCHYARD_VERSION, Switchyard.VERSION).build();
    }

    private static Response json(int status, Object body) {
        try {
            return Response.status(status).type(MediaType.APPLICATION_JSON).entity(MAPPER.writeValueAsString(body)).build();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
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

    private boolean authorized(String endpoint, String authorization) {
        boolean authorized = config.isPresent() && authorization != null
                && MessageDigest.isEqual(("Bearer " + config.get().secret()).getBytes(StandardCharsets.UTF_8), authorization.getBytes(StandardCharsets.UTF_8));
        if (!authorized) {
            // R-LOG-2: at most one line per address and minute (D-178)
            String address = session.getContext().getConnection().getRemoteAddr();
            if (FAILED_AUTHENTICATIONS.allow(address)) {
                LOG.warnf("A request to the %s endpoint from %s failed authentication: %s; further failures from this address are not logged for a minute",
                        endpoint, LogValues.quote(address, 64),
                        config.isEmpty() ? "Switchyard is not configured" : authorization == null ? "no secret" : "wrong secret");
            }
        }
        return authorized;
    }
}
