// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.InvalidTypeIdException;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import jakarta.persistence.EntityManager;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import org.keycloak.Config;
import org.keycloak.common.Version;
import org.keycloak.common.util.Time;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.ModelDuplicateException;
import org.keycloak.models.ModelException;
import org.keycloak.models.RealmModel;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.services.resource.RealmResourceProvider;
import org.keycloak.switchyard.common.ApplyAnswer;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureReport;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CloneBarrierAnswer;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CrossingChange;
import org.keycloak.switchyard.common.CutPage;
import org.keycloak.switchyard.common.CutTaken;
import org.keycloak.switchyard.common.DecisionAnswer.Outcome;
import org.keycloak.switchyard.common.LogValues;
import org.keycloak.switchyard.common.MissingReference;
import org.keycloak.switchyard.common.Release;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.common.SingleUseRemove;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.WireCodes;
import org.keycloak.switchyard.common.WireHeaders;
import org.keycloak.switchyard.spi.ItemCipher;
import org.keycloak.switchyard.spi.RateLimit;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.SwitchyardConfig;
import org.keycloak.switchyard.spi.SwitchyardMetrics;
import org.keycloak.switchyard.spi.capture.Applying;
import org.keycloak.switchyard.spi.capture.Dispatcher;
import org.keycloak.switchyard.spi.capture.GroupDispatch;
import org.keycloak.switchyard.spi.capture.Guard;
import org.keycloak.switchyard.spi.capture.Tracing;
import org.keycloak.switchyard.spi.outbox.OwnerKeys;
import org.keycloak.switchyard.spi.store.CloneBarrier;
import org.keycloak.switchyard.spi.store.Cycles;
import org.keycloak.switchyard.spi.store.DispatchStore;
import org.keycloak.switchyard.spi.store.KeyStripes;
import org.keycloak.switchyard.spi.store.ReleaseStore;
import org.keycloak.switchyard.spi.store.SourceCut;
import org.keycloak.switchyard.spi.store.StateStore;

/**
 * {@code POST /realms/{realm}/switchyard/apply}: applies a batch from the peer cluster in a transaction of its own per attempt (R-APL-1, D-265);
 * {@code GET /realms/master/switchyard/capture}: reports the cluster's capture state (R-CAP-1, R-CAP-5, D-73);
 * {@code GET /realms/master/switchyard/preflight}: reports the facts that the cluster's database holds (R-PRE-8, D-172);
 * {@code POST /realms/{realm}/switchyard/outcomes}: the controller's outcomes of delivered batches (R-APL-37, R-SPI-113);
 * {@code POST /realms/{realm}/switchyard/releases}: the other cluster's releases of retired obligations (R-APL-44).
 */
final class ApplyResource implements RealmResourceProvider {

    private static final Logger LOG = Logger.getLogger(ApplyResource.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final RateLimit FAILED_AUTHENTICATIONS = new RateLimit(Duration.ofMinutes(1), Clock.systemUTC());
    private static final RateLimit LATE_APPLIES = new RateLimit(Duration.ofMinutes(1), Clock.systemUTC());
    private static final RateLimit CROSSINGS = new RateLimit(Duration.ofMinutes(1), Clock.systemUTC());
    private static final RateLimit MISSING_REFERENCES = new RateLimit(Duration.ofMinutes(1), Clock.systemUTC());
    // its lock waits are not the capture's, so it counts none (R-MET-7)
    private static final Guard FENCE = new Guard();
    /** How long an outcome waits for the guard's locks before the controller reports it again. */
    private static final long OUTCOME_LOCK_MILLIS = 1_000;

    private final KeycloakSession session;
    private final Optional<SwitchyardConfig> config;
    private final Optional<Dispatcher> dispatcher;
    private final ReceiptGate admission = ReceiptGate.INSTANCE;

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
    public Response apply(@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization, @HeaderParam(WireHeaders.APPLY_BY) String applyBy, byte[] body) {
        if (!authorized("apply", authorization)) {
            return Response.status(Response.Status.UNAUTHORIZED).build();
        }
        // R-TRC-3: a child of the span that Keycloak's HTTP server continued from the delivery
        Span span = Tracing.startApply(session);
        try (Scope ignored = span.makeCurrent()) {
            Response response = applyBatch(body, applyBy);
            metrics().applied(response.getStatus());
            Tracing.outcome(span, switch (response.getStatus()) {
                case 200 -> "applied";
                case 409 -> "retry";
                case 422 -> "not_applicable";
                case 503 -> "too_late";
                default -> "invalid";
            });
            return versioned(response);
        } finally {
            span.end();
        }
    }

    /** The controller's outcomes of the batches this cluster delivered, stored before the answer (R-APL-37, D-376). */
    @POST
    @Path("outcomes")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response outcomes(@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization, byte[] body) {
        if (!authorized("outcomes", authorization)) {
            return Response.status(Response.Status.UNAUTHORIZED).build();
        }
        RealmModel realm = session.getContext().getRealm();
        ClusterName local = config.orElseThrow().cluster();
        OutcomeResource.Answer answer = OutcomeResource.handle(local, realm.getName(), body, Time.currentTimeMillis(),
                (epoch, settlements, now) -> {
                    // R-SPI-127, R-SPI-81: a missing reference retries with the backoff and the ready time of the direct route
                    DispatchStore.RetryLimit limit = new DispatchStore.RetryLimit(dispatcher.map(d -> d.readySince(CaptureRoute.PROXY)).orElse(now),
                            config.orElseThrow().outboxMaxRetryTime().toMillis(), GroupDispatch::backoff);
                    DispatchStore.Settled result = DispatchStore.Settled.NONE;
                    List<OutcomeResource.Settlement> plain = settlements.stream().filter(s -> !s.returned() && s.listed().isEmpty()).toList();
                    if (!plain.isEmpty()) {
                        result = KeycloakModelUtils.runJobInTransactionWithResult(session.getKeycloakSessionFactory(), job -> {
                            EntityManager em = job.getProvider(JpaConnectionProvider.class).getEntityManager();
                            DispatchStore.Settled settled = DispatchStore.Settled.NONE;
                            for (OutcomeResource.Settlement settlement : plain) {
                                settled = settled.plus(DispatchStore.settle(em, local, epoch, realm.getId(), settlement.attemptId(), settlement.failures(), now,
                                        limit));
                            }
                            return settled;
                        });
                    }
                    for (OutcomeResource.Settlement settlement : settlements) {
                        if (!settlement.returned() && settlement.listed().isEmpty()) {
                            continue;
                        }
                        result = result.plus(guardedOutcome(local, realm, epoch, settlement, now, limit));
                    }
                    DispatchStore.Settled stored = result;
                    // R-STA-45, R-MET-27: counted once its transaction committed
                    dispatcher.ifPresent(d -> {
                        d.obligations().confirmed(epoch, stored.confirmed());
                        d.obligations().deadLettered(stored.deadLettered());
                        for (OutcomeResource.Settlement settlement : plain) {
                            settlement.missing().forEach((group, missing) -> {
                                if (!stored.exhausted().contains(group)) {
                                    d.obligations().missingReference(group, realm.getName(), missing, local.peer());
                                }
                            });
                        }
                    });
                    if (!stored.exhausted().isEmpty()) {
                        LOG.errorf("The dispatch groups %s are dead letters after %s of failures: the other cluster lacks an object they name; fix the cause,"
                                + " then requeue or remove them", stored.exhausted(), config.orElseThrow().outboxMaxRetryTime());
                    }
                    return stored.groups();
                }, () -> dispatcher.ifPresent(d -> d.controller().checkNow()));
        return versioned(answer.error() == null ? Response.status(answer.status()).build() : error(answer.status(), answer.error(), null, answer.reason()));
    }

    /**
     * Settles a returned batch (R-SPI-122) or stores the lists of a confirmed one with its retirement (R-APL-43) under the guard's locks of the
     * attempt's users and sessions, as the direct route does; throws if the locks were not taken in time, so the controller reports it again.
     */
    private DispatchStore.Settled guardedOutcome(ClusterName local, RealmModel realm, String epoch, OutcomeResource.Settlement settlement, long now,
            DispatchStore.RetryLimit limit) {
        Set<String> users = new TreeSet<>();
        Set<String> sessions = new TreeSet<>();
        KeycloakModelUtils.runJobInTransaction(session.getKeycloakSessionFactory(), job -> {
            EntityManager em = job.getProvider(JpaConnectionProvider.class).getEntityManager();
            for (DispatchStore.Member member : DispatchStore.members(em, DispatchStore.attemptGroups(em, local, epoch, realm.getId(), settlement.attemptId()))) {
                // a hashed key names no ID to lock, such as a federated user's without import
                OwnerKeys.id(member.ownerKey(), "user").ifPresent(users::add);
                OwnerKeys.id(member.containerKey(), "user").ifPresent(users::add);
                OwnerKeys.id(member.ownerKey(), "session").ifPresent(sessions::add);
            }
        });
        DispatchStore.Settled[] settled = {DispatchStore.Settled.NONE};
        long refreshMillis = config.orElseThrow().captureRefreshInterval().toMillis();
        boolean locked = FENCE.run(session, realm.getId(), users, sessions, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(OUTCOME_LOCK_MILLIS),
                (locking, lockedRealm, rows) -> {
                    EntityManager em = locking.getProvider(JpaConnectionProvider.class).getEntityManager();
                    if (settlement.returned()) {
                        DispatchStore.returned(em, local, epoch, lockedRealm.getId(), settlement.attemptId(), settlement.crossing(), null, now, refreshMillis,
                                GroupDispatch::backoff);
                    } else {
                        DispatchStore.storeListings(em, local, epoch, lockedRealm.getId(), settlement.listed());
                        settled[0] = DispatchStore.settle(em, local, epoch, lockedRealm.getId(), settlement.attemptId(), settlement.failures(), now, limit);
                    }
                });
        if (!locked) {
            throw new IllegalStateException("the race guard's lock for attempt " + settlement.attemptId() + " was not taken in time");
        }
        return settled[0];
    }

    /**
     * Deletes the receipts of the obligations that the other cluster released, their lists and the stored lists that name them, in one
     * transaction, and acknowledges after its commit; obligations without a receipt here are acknowledged all the same (R-APL-44, R-SPI-125).
     */
    @POST
    @Path("releases")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response releases(@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization, byte[] body) {
        if (!authorized("releases", authorization)) {
            return Response.status(Response.Status.UNAUTHORIZED).build();
        }
        RealmModel realm = session.getContext().getRealm();
        ClusterName local = config.orElseThrow().cluster();
        Release release;
        try {
            release = MAPPER.readValue(body, Release.class);
        } catch (IOException e) {
            return versioned(error(400, WireCodes.INVALID_REQUEST, null, "the release cannot be read"));
        }
        if (release.source() != local.peer() || release.recordingEpoch() == null || !realm.getName().equals(release.realm())
                || release.obligationIds().size() > Release.MAX_OBLIGATIONS) {
            return versioned(error(400, WireCodes.INVALID_REQUEST, null, "the release must name the other cluster, its epoch, this realm and at most "
                    + Release.MAX_OBLIGATIONS + " obligations"));
        }
        ReleaseStore.Released released = KeycloakModelUtils.runJobInTransactionWithResult(session.getKeycloakSessionFactory(), job -> ReleaseStore.release(
                job.getProvider(JpaConnectionProvider.class).getEntityManager(), local, release.source(), release.recordingEpoch(), realm.getId(),
                release.obligationIds()));
        LOG.debugf("Released %d receipts, %d of their lists and %d listed attempts of %s in realm %s", released.receipts(), released.lists(),
                released.listedAttempts(), release.source(), realm.getName());
        return versioned(Response.noContent().build());
    }

    @GET
    @Path("capture")
    @Produces(MediaType.APPLICATION_JSON)
    public Response capture(@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization, @QueryParam("limit") Long limit) {
        if (!Config.getAdminRealm().equals(session.getContext().getRealm().getName())) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        if (!authorized("capture", authorization) || dispatcher.isEmpty()) {
            return Response.status(Response.Status.UNAUTHORIZED).build();
        }
        return captureReport(dispatcher.get().capture().report(), limit);
    }

    /**
     * Commits or copies a routing decision (R-PRX-157); once stored, the node acts on it, notifies the other nodes, and removes the work of a
     * cycle that the decision ended (R-SPI-85, R-CAP-28).
     */
    @POST
    @Path("decision")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response decision(@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization, @QueryParam("site") String site, byte[] body) {
        if (!Config.getAdminRealm().equals(session.getContext().getRealm().getName())) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        if (!authorized("decision", authorization)) {
            return Response.status(Response.Status.UNAUTHORIZED).build();
        }
        ClusterName local = config.orElseThrow().cluster();
        DecisionResource.Answer answer = DecisionResource.commit(site, body,
                (decision, at) -> KeycloakModelUtils.runJobInTransactionWithResult(session.getKeycloakSessionFactory(),
                        job -> StateStore.commit(job.getProvider(JpaConnectionProvider.class).getEntityManager(), decision, at, local,
                                Time.currentTimeMillis())));
        if (answer.status() == 200 && answer.answer().outcome() == Outcome.COMMITTED && dispatcher.isPresent()) {
            CaptureRecord before = dispatcher.get().capture().view();
            dispatcher.get().capture().decided(session, answer.answer().state());
            if (!Objects.equals(before == null ? null : before.recordingEpoch(), answer.answer().state().recordingEpoch())) {
                Cycles.clean(session.getKeycloakSessionFactory());
            }
        }
        return versioned(answer.error() == null ? json(answer.status(), answer.answer()) : error(answer.status(), answer.error(), null, answer.reason()));
    }

    /** Reads the stored decision fresh, so the controller can resolve an uncertain commit (R-PRX-161); 404 without one. */
    @GET
    @Path("decision")
    @Produces(MediaType.APPLICATION_JSON)
    public Response decision(@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization) {
        if (!Config.getAdminRealm().equals(session.getContext().getRealm().getName())) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        if (!authorized("decision", authorization)) {
            return Response.status(Response.Status.UNAUTHORIZED).build();
        }
        Optional<CaptureRecord> stored = KeycloakModelUtils.runJobInTransactionWithResult(session.getKeycloakSessionFactory(),
                job -> StateStore.read(job.getProvider(JpaConnectionProvider.class).getEntityManager()));
        return versioned(stored.map(state -> json(200, state)).orElseGet(() -> error(404, "no_decision", null, "this cluster stores no decision")));
    }

    /**
     * Fences a generation, so no commit or copy at or below it is stored any more, and reads the stored decision in the same transaction, so the
     * controller can resolve an uncertain commit without a delayed one landing afterwards (R-PRX-163); 404 without a decision.
     */
    @POST
    @Path("decision/fence")
    @Produces(MediaType.APPLICATION_JSON)
    public Response fence(@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization, @QueryParam("generation") String generation) {
        if (!Config.getAdminRealm().equals(session.getContext().getRealm().getName())) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        if (!authorized("decision", authorization)) {
            return Response.status(Response.Status.UNAUTHORIZED).build();
        }
        long fenced;
        try {
            fenced = Long.parseLong(generation == null ? "" : generation);
        } catch (NumberFormatException e) {
            fenced = 0;
        }
        if (fenced < 1) {
            return versioned(error(400, WireCodes.INVALID_REQUEST, null, "the generation must be a positive number"));
        }
        long at = fenced;
        Optional<CaptureRecord> stored = KeycloakModelUtils.runJobInTransactionWithResult(session.getKeycloakSessionFactory(),
                job -> StateStore.fence(job.getProvider(JpaConnectionProvider.class).getEntityManager(), at));
        return versioned(stored.map(state -> json(200, state)).orElseGet(() -> error(404, "no_decision", null, "this cluster stores no decision")));
    }

    /**
     * Polls the clone barrier of the epoch: samples it once in a transaction of its own, then checks it in another, so the sample's own
     * transaction has ended (R-CAP-26).
     */
    @POST
    @Path("clone-barrier")
    @Produces(MediaType.APPLICATION_JSON)
    public Response cloneBarrier(@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization, @QueryParam("epoch") String epoch) {
        if (!Config.getAdminRealm().equals(session.getContext().getRealm().getName())) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        if (!authorized("clone-barrier", authorization)) {
            return Response.status(Response.Status.UNAUTHORIZED).build();
        }
        if (epoch == null || epoch.isBlank()) {
            return versioned(error(400, WireCodes.INVALID_REQUEST, null, "the epoch is missing"));
        }
        ClusterName local = config.orElseThrow().cluster();
        CloneBarrierAnswer sampled = inOwnTransaction(em -> CloneBarrier.sample(em, CloneBarrier.database(em), epoch, local, Time.currentTimeMillis()));
        CloneBarrierAnswer answer = sampled.phase() != CloneBarrierAnswer.Phase.WAITING ? sampled
                : inOwnTransaction(em -> CloneBarrier.check(em, CloneBarrier.database(em), epoch, local));
        return versioned(json(answer.phase() == CloneBarrierAnswer.Phase.REFUSED ? 409 : 200, answer));
    }

    /**
     * Stores the clone-ready marker of the epoch once the barrier is open; a barrier that still waits writes nothing (R-CAP-26).
     */
    @POST
    @Path("clone-marker")
    @Produces(MediaType.APPLICATION_JSON)
    public Response cloneMarker(@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization, @QueryParam("epoch") String epoch,
            @QueryParam("marker") String marker) {
        if (!Config.getAdminRealm().equals(session.getContext().getRealm().getName())) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        if (!authorized("clone-marker", authorization)) {
            return Response.status(Response.Status.UNAUTHORIZED).build();
        }
        if (epoch == null || epoch.isBlank()) {
            return versioned(error(400, WireCodes.INVALID_REQUEST, null, "the epoch is missing"));
        }
        ClusterName local = config.orElseThrow().cluster();
        CloneBarrierAnswer answer;
        try {
            answer = inOwnTransaction(em -> CloneBarrier.mark(em, CloneBarrier.database(em), epoch, marker, local, Time.currentTimeMillis()));
        } catch (IllegalArgumentException e) {
            return versioned(error(400, WireCodes.INVALID_REQUEST, null, e.getMessage()));
        }
        return versioned(json(answer.phase() == CloneBarrierAnswer.Phase.REFUSED ? 409 : 200, answer));
    }

    /**
     * Takes a fixed cut of this source's outstanding obligations of the epoch for a switch (R-PRX-156, D-359); 409 with the stored state if the
     * source does not record the epoch, or with the count if it holds more than {@code maxBacklog} of them (R-PRX-162).
     */
    @POST
    @Path("cut")
    @Produces(MediaType.APPLICATION_JSON)
    public Response takeCut(@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization, @QueryParam("epoch") String epoch,
            @QueryParam("maxBacklog") Long maxBacklog) {
        Response refused = refuseControllerRoute("cut", authorization);
        return refused != null ? refused : answer(CutResource.take(epoch, maxBacklog, cuts()));
    }

    /**
     * One page of the blockers of a cut, read from the current outbox (R-SPI-93): members not accepted by queue {@code incarnation}, in the
     * blocking groups after group ID {@code after}.
     */
    @GET
    @Path("cut/{cut}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response cutPage(@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization, @PathParam("cut") String cutId,
            @QueryParam("incarnation") String incarnation, @QueryParam("after") String after, @QueryParam("limit") Integer limit) {
        Response refused = refuseControllerRoute("cut", authorization);
        return refused != null ? refused : answer(CutResource.page(cutId, incarnation, after, limit, cuts()));
    }

    /**
     * Completes a cut once the switch it guarded committed, or invalidates it for an abandoned switch; 409 if it is no longer open.
     */
    @POST
    @Path("cut/{cut}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response closeCut(@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization, @PathParam("cut") String cutId,
            @QueryParam("outcome") String outcome) {
        Response refused = refuseControllerRoute("cut", authorization);
        return refused != null ? refused : answer(CutResource.close(cutId, outcome, cuts()));
    }

    private CutResource.Store cuts() {
        ClusterName local = config.orElseThrow().cluster();
        return new CutResource.Store() {
            @Override
            public CutTaken take(String epoch, String cutId, Long maxBacklog) {
                return inOwnTransaction(em -> SourceCut.take(em, local, epoch, cutId, Time.currentTimeMillis(), maxBacklog));
            }

            @Override
            public CutPage page(String cutId, String incarnation, String after, int limit) {
                return inOwnTransaction(em -> SourceCut.page(em, cutId, incarnation, after, limit));
            }

            @Override
            public boolean close(String cutId, boolean complete) {
                return inOwnTransaction(em -> complete ? SourceCut.complete(em, cutId) : SourceCut.invalidate(em, cutId));
            }
        };
    }

    private static Response answer(CutResource.Answer answer) {
        if (answer.error() != null) {
            return versioned(error(answer.status(), answer.error(), null, answer.reason()));
        }
        return versioned(answer.body() == null ? Response.status(answer.status()).build() : json(answer.status(), answer.body()));
    }

    private Response refuseControllerRoute(String endpoint, String authorization) {
        if (!Config.getAdminRealm().equals(session.getContext().getRealm().getName())) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        if (!authorized(endpoint, authorization)) {
            return Response.status(Response.Status.UNAUTHORIZED).build();
        }
        return null;
    }

    private <T> T inOwnTransaction(Function<EntityManager, T> work) {
        return KeycloakModelUtils.runJobInTransactionWithResult(session.getKeycloakSessionFactory(),
                job -> work.apply(job.getProvider(JpaConnectionProvider.class).getEntityManager()));
    }

    private Response captureReport(CaptureReport report, Long limit) {
        CaptureReport current;
        try {
            current = dispatcher.orElseThrow().capture().report(session, report, limit);
        } catch (RuntimeException e) {
            LOG.warnf("Cannot read the outbox counts for the capture report: %s", e.toString());
            return versioned(error(503, "outbox_unavailable", null, "cannot read the current outbox counts"));
        }
        return versioned(json(200, current));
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
        return versioned(json(200, DatabaseFactsReader.read(session, dispatcher.map(d -> d.capture().exactSummary(session)).orElse(null))));
    }

    private Response applyBatch(byte[] body, String applyByHeader) {
        RealmModel realm = session.getContext().getRealm();
        Long applyBy;
        try {
            applyBy = applyByHeader == null ? null : Long.valueOf(applyByHeader.trim());
        } catch (NumberFormatException e) {
            return error(400, WireCodes.INVALID_REQUEST, null, "the header " + WireHeaders.APPLY_BY + " must be a time in epoch milliseconds");
        }
        SwitchyardBatch batch;
        try {
            batch = MAPPER.readValue(body, SwitchyardBatch.class);
        } catch (InvalidTypeIdException e) {
            return notApplicable(null, "unknown item type " + e.getTypeId());
        } catch (JsonProcessingException e) {
            return error(400, WireCodes.INVALID_BATCH, null, "the batch is not valid JSON for the wire contract");
        } catch (IOException e) {
            return error(400, WireCodes.INVALID_BATCH, null, "the batch cannot be read");
        }
        if (batch.sourceVersion() == null || batch.sourceVersion().isBlank()) {
            return error(400, WireCodes.INVALID_BATCH, null, "the batch has no sourceVersion");
        }
        if (!realm.getName().equals(batch.realm())) {
            return notApplicable(null, "the batch is for realm " + batch.realm());
        }
        List<String> violations = admission.violations(batch, config.map(SwitchyardConfig::cluster).orElse(null), applyBy);
        if (!violations.isEmpty()) {
            LOG.warnf("Refused batch %s from %s for realm %s, as it is not valid: %s", batch.batchId(), batch.sourceCluster(), realm.getName(),
                    String.join("; ", violations));
            return error(400, WireCodes.INVALID_BATCH, null, String.join("; ", violations));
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
                LOG.errorf("Rejected batch %s from %s for realm %s with keyId %s at item %d: %s; correct the configuration, then requeue the dead letters that the source's outbox keeps", batch.batchId(), batch.sourceCluster(),
                        realm.getName(), batch.keyId(), i, e.getMessage());
                return notApplicable(i, "keyId " + batch.keyId() + ": " + e.getMessage());
            }
        }
        boolean[] ran = {false};
        int[] replaced = {0};
        List<List<ApplyAnswer.Listing>> listings = new ArrayList<>(List.of(List.of()));
        Guard.Work work = (applying, applyingRealm, rows) -> {
            if (applyBy != null && Time.currentTimeMillis() > applyBy) {
                throw new TooLate();
            }
            ran[0] = true;
            applying.setAttribute(Switchyard.MIRROR_INBOUND_APPLY, Boolean.TRUE);
            Applying.mark(applying);
            EntityManager em = applying.getProvider(JpaConnectionProvider.class).getEntityManager();
            ClusterName local = config.orElseThrow().cluster();
            ReceiptGate.Admitted admitted = admitAfterLocks(em, items, applyBy, Time::currentTimeMillis, () -> {
            }, () -> admission.admit(em, applyingRealm.getId(), batch,
                    positions -> CrossingRefusals.check(em, local, applyingRealm.getId(), batch, sealed, items, positions)));
            BatchApplier applier = new BatchApplier(applying, applyingRealm, batch.sourceVersion(), metrics());
            List<Integer> applied = new ArrayList<>();
            for (int i = 0; i < items.size(); i++) {
                if (admitted.skip().contains(i)) {
                    continue;
                }
                try {
                    applier.apply(items.get(i));
                } catch (NotApplicableException | ModelException e) {
                    throw new Rejected(i, e);
                }
                applied.add(i);
            }
            // R-APL-42: after the effects, so the lists name only attempts that read the state before them
            List<ApplyAnswer.Listing> listed = new ArrayList<>(admitted.stored());
            listed.addAll(Settling.settle(em, local, applyingRealm.getId(), batch, sealed, items, applied, Time.currentTimeMillis(),
                    count -> replaced[0] = count));
            listings.set(0, listed);
        };
        try {
            if (applyBy == null) {
                FENCE.unguarded(session, realm.getId(), work);
            } else {
                // R-DLV-18, D-265: the rows first, so a later batch of the same user or session waits for this one; then the time
                long left = applyBy - Time.currentTimeMillis();
                if (left <= 0 || !FENCE.run(session, realm.getId(), users(items), sessions(items), System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(left), work)) {
                    return tooLate(batch, realm, applyBy);
                }
            }
        } catch (TooLate e) {
            return tooLate(batch, realm, applyBy);
        } catch (CrossingRefusals.Refused e) {
            if (CROSSINGS.allow("crossing")) {
                LOG.infof("Refused batch %s from %s for realm %s, as %d of its updates cross changes of this cluster that are not confirmed yet;"
                        + " the source settles or sends them again", batch.batchId(), batch.sourceCluster(), realm.getName(), e.changes().size());
            }
            countRefused(e.changes(), sealed, items);
            return json(409, CrossingChange.Refusal.of(e.changes()));
        } catch (ReceiptGate.NotActive e) {
            LOG.warnf("Refused, for a retry, batch %s from %s for realm %s in epoch %s: %s",
                    batch.batchId(), batch.sourceCluster(), realm.getName(), batch.recordingEpoch(), e.getMessage());
            return error(409, WireCodes.EPOCH_NOT_ACTIVE, null, e.getMessage());
        } catch (Rejected e) {
            if (e.cause instanceof MissingReferenceException missing) {
                // R-APL-7: the source retries until an edit on this cluster adds the object (R-SPI-127), and logs it once per group
                if (MISSING_REFERENCES.allow(missing.missing().kind().code())) {
                    LOG.infof("Refused, for a retry by the source, batch %s from %s for realm %s at item %d: %s;"
                            + " further refusals for a missing object of this kind are not logged for a minute",
                            batch.batchId(), batch.sourceCluster(), realm.getName(), e.item, missing.getMessage());
                }
                metrics().missingReference(missing.missing().kind());
                return json(409, MissingReference.Refusal.of(e.item, missing.missing()));
            }
            Refusal refusal = Refusal.of(e.cause);
            if (refusal.status() == 409) {
                LOG.warnf("Refused, for a retry, batch %s from %s for realm %s at item %d: %s",
                        batch.batchId(), batch.sourceCluster(), realm.getName(), e.item, e.cause.getMessage());
            } else {
                LOG.errorf("Rejected batch %s from %s for realm %s at item %d: %s; fix the cause, then requeue the dead letters that the source's outbox keeps",
                        batch.batchId(), batch.sourceCluster(), realm.getName(), e.item, e.cause.getMessage());
            }
            return error(refusal.status(), refusal.error(), e.item, e.cause.getMessage());
        }
        if (!ran[0]) {
            return error(422, WireCodes.NOT_APPLICABLE, null, "the realm " + realm.getName() + " no longer exists");
        }
        if (replaced[0] > 0) {
            metrics().settled(SwitchyardMetrics.Settled.APPLY, replaced[0]);
        }
        return json(200, new ApplyAnswer(listings.get(0)));
    }

    // R-MET-36: a batch counts once for each reason and wire type among its refused items
    private void countRefused(List<CrossingChange> changes, List<SwitchyardItem> sealed, List<SwitchyardPayload> items) {
        SwitchyardMetrics current = metrics();
        if (!current.enabled()) {
            return;
        }
        Map<String, String> types = new HashMap<>();
        for (int i = 0; i < sealed.size(); i++) {
            types.put(sealed.get(i).obligationId(), SwitchyardItem.typeOf(items.get(i)));
        }
        changes.stream().map(change -> Map.entry(change.reason(), Objects.requireNonNullElse(types.get(change.refusedObligationId()), "unknown"))).distinct()
                .forEach(pair -> current.crossingRefused(pair.getKey(), pair.getValue()));
    }

    /**
     * Locks the stripes of the batch's single-use keys, the last of its locks, then checks the deadline again before it admits the batch
     * (R-APL-45, L-43): a copy that passes holds every lock it needs until it commits, so a later batch of the same key applies after it.
     */
    static ReceiptGate.Admitted admitAfterLocks(EntityManager em, List<SwitchyardPayload> items, Long applyBy, LongSupplier clock, Runnable afterLocks,
            Supplier<ReceiptGate.Admitted> admit) {
        lockKeys(em, items);
        afterLocks.run();
        if (applyBy != null && clock.getAsLong() > applyBy) {
            throw new TooLate();
        }
        return admit.get();
    }

    // D-390: without waiting, as the guard holds rows, so a local writer that holds a stripe makes the guard retry
    private static void lockKeys(EntityManager em, List<SwitchyardPayload> items) {
        List<String> keys = new ArrayList<>();
        for (SwitchyardPayload item : items) {
            switch (item) {
                case SingleUsePut put -> keys.add(put.key());
                case SingleUseRemove remove -> keys.add(remove.key());
                default -> {
                }
            }
        }
        try {
            KeyStripes.lock(em, keys, false);
        } catch (KeyStripes.Busy e) {
            throw new Guard.LockFailed(e.getCause());
        }
    }

    private static Set<String> users(List<SwitchyardPayload> items) {
        Set<String> users = new LinkedHashSet<>();
        items.stream().map(SwitchyardPayload::userId).filter(Objects::nonNull).forEach(users::add);
        return users;
    }

    private static Set<String> sessions(List<SwitchyardPayload> items) {
        Set<String> sessions = new LinkedHashSet<>();
        for (SwitchyardPayload item : items) {
            String id = switch (item) {
                case SessionSync sync -> sync.sessionId();
                case SessionLogout logout -> logout.sessionId();
                default -> null;
            };
            if (id != null) {
                sessions.add(id);
            }
        }
        return sessions;
    }

    private Response tooLate(SwitchyardBatch batch, RealmModel realm, long applyBy) {
        long late = Time.currentTimeMillis() - applyBy;
        if (LATE_APPLIES.allow("late")) {
            LOG.warnf("Refused batch %s from %s for realm %s, as it could not apply before %s (%d ms late), so the proxy will retry it;"
                            + " if this repeats, check that the clocks of the proxy and of this cluster agree; further refusals are not logged for a minute",
                    batch.batchId(), batch.sourceCluster(), realm.getName(), WireHeaders.APPLY_BY, Math.max(0, late));
        }
        return error(503, WireCodes.APPLY_TOO_LATE, null, "the batch could not apply before " + WireHeaders.APPLY_BY);
    }

    /** The apply passed the time of {@link WireHeaders#APPLY_BY} after it locked the rows; it rolls the attempt back. */
    static final class TooLate extends RuntimeException {
        TooLate() {
            super(null, null, false, false);
        }
    }

    /** An item that cannot apply; it rolls the attempt back. */
    private static final class Rejected extends RuntimeException {
        final int item;
        final RuntimeException cause;

        Rejected(int item, RuntimeException cause) {
            super(cause.getMessage(), null, false, false);
            this.item = item;
            this.cause = cause;
        }
    }

    /**
     * The answer to an item that cannot apply, other than a missing object: {@code 409} for a model exception other than a duplicate, which may
     * be a race that one more attempt fixes, and {@code 422} for the rest, which do not change with a retry (R-APL-32).
     */
    record Refusal(int status, String error) {

        static Refusal of(RuntimeException cause) {
            if (cause instanceof ModelException && !(cause instanceof ModelDuplicateException)) {
                return new Refusal(409, WireCodes.APPLY_RETRY);
            }
            return new Refusal(422, WireCodes.NOT_APPLICABLE);
        }
    }

    private SwitchyardMetrics metrics() {
        return dispatcher.map(Dispatcher::metrics).orElse(SwitchyardMetrics.NONE);
    }

    private Response notApplicable(Integer item, String reason) {
        session.getTransactionManager().setRollbackOnly();
        return error(422, WireCodes.NOT_APPLICABLE, item, reason);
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
