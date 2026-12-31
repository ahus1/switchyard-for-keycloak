// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.runtime.configuration.DurationConverter;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.Admission;
import org.keycloak.switchyard.common.CaptureReport;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.LogValues;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.common.Release;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.WireHeaders;
import org.keycloak.switchyard.proxy.common.BearerAuth;
import org.keycloak.switchyard.proxy.common.CacheClusterSummary;
import org.keycloak.switchyard.proxy.common.ClusterVersions;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.ObservedCapture;
import org.keycloak.switchyard.proxy.common.QueuedBatch;
import org.keycloak.switchyard.proxy.common.RateLimitedLog;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.common.Tracing;
import org.keycloak.switchyard.proxy.freeze.OperatorRules;
import org.keycloak.switchyard.proxy.freeze.RulesFile;
import org.keycloak.switchyard.proxy.freeze.WriteGate;
import org.keycloak.switchyard.proxy.ingestion.AdmissionFence;
import org.keycloak.switchyard.proxy.ingestion.CaptureMonitor;
import org.keycloak.switchyard.proxy.ingestion.EpochProof;
import org.keycloak.switchyard.proxy.ingestion.Ingestion;
import org.keycloak.switchyard.proxy.ingestion.NodeReplies;
import org.keycloak.switchyard.proxy.ingestion.NodeReports;
import org.keycloak.switchyard.proxy.ingestion.RouteCheck;
import org.keycloak.switchyard.proxy.ingestion.RouteHandover;
import org.keycloak.switchyard.proxy.queue.ReleaseRelay;
import org.keycloak.switchyard.proxy.queue.SpillDirectory;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.queue.TargetStats;
import org.keycloak.switchyard.proxy.routing.CutoverCheck;
import org.keycloak.switchyard.proxy.routing.CutoverRun;
import org.keycloak.switchyard.proxy.routing.Routing;
import org.keycloak.switchyard.proxy.routing.RoutingDecisions;
import org.keycloak.switchyard.proxy.routing.SwitchEntry;
import org.keycloak.switchyard.proxy.state.CaptureBarrier;
import org.keycloak.switchyard.proxy.state.CaptureChange;
import org.keycloak.switchyard.proxy.state.ControllerProtocol;
import org.keycloak.switchyard.proxy.state.ControllerStatus;
import org.keycloak.switchyard.proxy.state.ProxyMembership;
import org.keycloak.switchyard.proxy.state.StateStore;
import org.keycloak.switchyard.proxy.state.Timeline;

/** The routes under {@code /q/switchyard/} that operators and the extension call, and the status page, on the controller's regular listener (C-11, R-CFG-18). */
@ApplicationScoped
public class ManagementRoutes {

    private static final long ENTRY_POLL_MILLIS = 50;
    private static final Logger LOG = Logger.getLogger(ManagementRoutes.class);
    private static final long MAX_BODY_BYTES = 16L * 1024 * 1024;
    private static final long MAX_PURGE_BODY_BYTES = 1024;
    /** As the controller's control calls: two names of {@link #MAX_NAME_CHARS} characters may be escaped to six bytes each. */
    private static final long MAX_FENCE_BODY_BYTES = 16L * 1024;
    private static final int MAX_NAME_CHARS = 256;
    private static final long MAX_NODE_REPORT_BYTES = 64L * 1024;
    private static final String LOGO_PATH = "/switchyard.svg";
    private static final String COMPACT_LOGO_PATH = "/switchyard-compact.svg";
    private static final String FAVICON_PATH = "/favicon.svg";
    private static final Buffer LOGO = readImage("switchyard.svg");
    private static final Buffer COMPACT_LOGO = readImage("switchyard-compact.svg");
    private static final Buffer FAVICON = readImage("switchyard-favicon.svg");

    @Inject
    BearerAuth auth;

    @Inject
    Ingestion ingestion;

    @Inject
    ReleaseRelay releases;

    @Inject
    Tracing tracing;

    @Inject
    ObjectMapper mapper;

    @Inject
    SwitchyardEventStore store;

    @Inject
    StateStore modes;

    @Inject
    ReadinessMonitor readiness;

    @Inject
    CaptureMonitor captures;

    @Inject
    RoutingDecisions decisions;

    @Inject
    Clock clock;

    @Inject
    EpochProof epochProof;

    @Inject
    NodeReports nodeReports;

    @Inject
    ClusterVersions versions;

    @Inject
    SwitchyardConfig config;

    @Inject
    Preflight preflight;

    @Inject
    CutoverRun cutoverRun;

    @Inject
    ControllerStatus controllerStatus;

    @Inject
    Vertx vertx;

    @Inject
    OperatorRules operatorRules;

    @Inject
    WriteGate writeGate;

    @Inject
    CaptureOperations captureOperations;

    @Inject
    ProxyMembership membership;

    @Inject
    SpillDirectory spillDirectory;

    private final RateLimitedLog authFailures = new RateLimitedLog(LOG);
    private final RateLimitedLog versionRefusals = new RateLimitedLog(LOG);

    @ConfigProperty(name = "quarkus.application.version")
    String proxyVersion;

    /** Registers the routes; {@link RoleRoutes} calls it in the controller role only. */
    public void register(Router router) {
        router.route("/q/switchyard/*").handler(this::authenticate);
        router.post("/q/switchyard/events").order(-1).handler(ctx -> {
            // D-387: the extension counts only an answer with this header as the controller's, also a refusal before the body is read
            ctx.response().putHeader(WireHeaders.SWITCHYARD_VERSION, proxyVersion);
            ctx.next();
        });
        router.post("/q/switchyard/events")
                .handler(BodyHandler.create(false).setBodyLimit(MAX_BODY_BYTES))
                .handler(this::ingest);
        router.get("/q/switchyard/admission").order(-1).handler(ctx -> {
            // as for the events: the extension counts only an answer with this header as the controller's
            ctx.response().putHeader(WireHeaders.SWITCHYARD_VERSION, proxyVersion);
            ctx.next();
        });
        router.get("/q/switchyard/admission").handler(this::admission);
        router.post("/q/switchyard/releases").order(-1).handler(ctx -> {
            // as for the events: the extension counts only an answer with this header as the controller's
            ctx.response().putHeader(WireHeaders.SWITCHYARD_VERSION, proxyVersion);
            ctx.next();
        });
        router.post("/q/switchyard/releases")
                .handler(BodyHandler.create(false).setBodyLimit(MAX_NODE_REPORT_BYTES))
                .handler(this::release);
        router.post("/q/switchyard/nodes")
                .handler(BodyHandler.create(false).setBodyLimit(MAX_NODE_REPORT_BYTES))
                .handler(this::nodeReport);
        // both take the membership lock, which a capture commit holds while it waits for a cluster, so they must not block the event loop
        router.get("/q/switchyard/status").blockingHandler(this::status, false);
        router.get("/").blockingHandler(this::statusPage, false);
        router.get(LOGO_PATH).handler(ctx -> image(ctx, LOGO));
        router.get(COMPACT_LOGO_PATH).handler(ctx -> image(ctx, COMPACT_LOGO));
        router.get(FAVICON_PATH).handler(ctx -> image(ctx, FAVICON));
        router.post("/q/switchyard/cutover")
                .handler(BodyHandler.create(false).setBodyLimit(MAX_PURGE_BODY_BYTES))
                .blockingHandler(this::cutover, false);
        router.post("/q/switchyard/capture")
                .handler(BodyHandler.create(false).setBodyLimit(MAX_PURGE_BODY_BYTES))
                .blockingHandler(this::capture, false);
        router.post("/q/switchyard/route")
                .handler(BodyHandler.create(false).setBodyLimit(MAX_PURGE_BODY_BYTES))
                .blockingHandler(this::route, false);
        router.post("/q/switchyard/proxies/fence")
                .handler(BodyHandler.create(false).setBodyLimit(MAX_FENCE_BODY_BYTES))
                .blockingHandler(this::fence, false);
        router.post("/q/switchyard/preflight").blockingHandler(this::runPreflight, false);
        router.post("/q/switchyard/timeline/clear").blockingHandler(this::clearTimeline, false);
        router.post("/q/switchyard/rules/reload").blockingHandler(this::reloadRules, false);
        router.post("/q/switchyard/queue/purge")
                .handler(BodyHandler.create(false).setBodyLimit(MAX_PURGE_BODY_BYTES))
                .blockingHandler(this::purge, false);
    }

    private void authenticate(RoutingContext ctx) {
        if (auth.matches(ctx.request().getHeader(HttpHeaders.AUTHORIZATION))) {
            ctx.next();
        } else {
            String caller = caller(ctx);
            authFailures.warn(caller, "Management request from %s failed authentication", caller);
            ctx.response().setStatusCode(401).putHeader("WWW-Authenticate", "Bearer").end();
        }
    }

    private static String caller(RoutingContext ctx) {
        var address = ctx.request().remoteAddress();
        return address == null ? "unknown" : address.hostAddress() != null ? address.hostAddress() : address.host();
    }

    private void nodeReport(RoutingContext ctx) {
        NodeReport report;
        try {
            report = mapper.readValue(ctx.body().buffer().getBytes(), NodeReport.class);
        } catch (IOException | RuntimeException e) {
            reject(ctx, "malformed node report");
            return;
        }
        if (report == null || report.cluster() == null || report.nodeName() == null || report.nodeName().isBlank()
                || report.captureState() == null || report.refreshIntervalMillis() <= 0) {
            reject(ctx, "a node report needs a cluster, a node name, a capture state and a positive refresh interval");
            return;
        }
        if (report.departing()) {
            if (report.incarnation() == null) {
                reject(ctx, "a departure needs a process incarnation");
                return;
            }
            nodeReports.depart(report);
            ctx.response().setStatusCode(204).end();
            return;
        }
        nodeReports.put(report);
        try {
            ctx.response().setStatusCode(200).putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                    .end(mapper.writeValueAsString(new NodeReplies(store, epochProof.gate(), config.delivery().requestTimeout().toMillis()).reply(report, clock.millis())));
        } catch (JsonProcessingException e) {
            ctx.fail(e);
        }
    }

    /** R-PRX-167: whether the queue toward the source's peer accepts batches and whether the peer is ready, which reads no body, stores nothing and counts nothing. */
    private void admission(RoutingContext ctx) {
        ClusterName source;
        try {
            source = ClusterName.valueOf(String.valueOf(ctx.request().getParam("source")));
        } catch (IllegalArgumentException e) {
            reject(ctx, "the check needs the query parameter source, BLUE or GREEN");
            return;
        }
        try {
            ctx.response().putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                    .end(mapper.writeValueAsString(new Admission(store.accepting(source.peer()), readiness.isReady(source.peer()))));
        } catch (JsonProcessingException e) {
            ctx.fail(e);
        }
    }

    /** R-PRX-165: answers {@code 204} only after the other cluster acknowledged the release, and any other status or no answer makes the source send it again. */
    private void release(RoutingContext ctx) {
        Release release;
        try {
            release = mapper.readValue(ctx.body().buffer().getBytes(), Release.class);
        } catch (IOException | RuntimeException e) {
            reject(ctx, "malformed release");
            return;
        }
        String problem = validate(release);
        if (problem != null) {
            reject(ctx, problem);
            return;
        }
        releases.pass(release).onSuccess(status -> {
            if (status / 100 == 2) {
                ctx.response().setStatusCode(204).end();
            } else {
                LOG.debugf("Cluster %s answered the release of %d obligations with HTTP %d", release.source().peer(), release.obligationIds().size(), status);
                ctx.response().setStatusCode(502).putHeader(HttpHeaders.CONTENT_TYPE, "text/plain")
                        .end("cluster " + release.source().peer() + " answered the release with HTTP " + status);
            }
        }).onFailure(e -> {
            LOG.debugf("Cluster %s did not acknowledge the release of %d obligations: %s", release.source().peer(), release.obligationIds().size(), e.toString());
            ctx.response().setStatusCode(502).putHeader(HttpHeaders.CONTENT_TYPE, "text/plain")
                    .end("cluster " + release.source().peer() + " did not acknowledge the release");
        });
    }

    private static String validate(Release release) {
        if (release == null || release.source() == null) {
            return "missing source";
        }
        if (release.realm() == null || release.realm().isBlank() || release.realm().length() > MAX_NAME_CHARS) {
            return "missing or too long realm";
        }
        if (release.recordingEpoch() == null || release.recordingEpoch().isBlank()) {
            return "missing recordingEpoch";
        }
        if (release.obligationIds().isEmpty() || release.obligationIds().size() > Release.MAX_OBLIGATIONS) {
            return "a release names between 1 and " + Release.MAX_OBLIGATIONS + " obligations";
        }
        if (release.obligationIds().stream().anyMatch(id -> id == null || id.isBlank())) {
            return "blank obligation ID";
        }
        return null;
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
        if (batch.userIds() == null) {
            // R-WIRE-1: an absent list means none
            batch = new SwitchyardBatch(batch.schemaVersion(), batch.batchId(), batch.sourceCluster(), batch.sourceVersion(), batch.keyId(),
                    batch.realm(), batch.createdAt(), List.of(), batch.sessionIds(), batch.singleUseKeys(), batch.items(), batch.unguarded(), batch.recordingEpoch(), batch.attemptId());
        }
        versions.record(batch.sourceCluster(), ctx.request()::getHeader);
        String extensionVersion = ctx.request().getHeader(WireHeaders.SWITCHYARD_VERSION);
        if (extensionVersion != null && !extensionVersion.isBlank() && !extensionVersion.equals(proxyVersion)) {
            String reason = "the extension of " + batch.sourceCluster() + " runs Switchyard " + extensionVersion + ", the proxy " + proxyVersion;
            versionRefusals.warn(batch.sourceCluster().name(), "Batch from %s refused: the extension of %s runs Switchyard %s, the proxy %s", batch.sourceCluster(),
                    batch.sourceCluster(), LogValues.quote(extensionVersion, 64), proxyVersion);
            refuse(ctx, 409, StatusCode.VERSION_MISMATCH, reason, "run the Switchyard release of the proxy on every node of " + batch.sourceCluster()
                    + "; its outbox keeps the batch and sends it again");
            return;
        }
        var admission = new AdmissionFence(decisions::establishedEpoch, clock).admission(batch, ctx.request().getHeader(WireHeaders.ACCEPT_BY),
                ctx.request().getHeader(WireHeaders.QUEUE_ID));
        ClusterName source = batch.sourceCluster();
        ingestion.admit(batch, ctx.body().length(), tracing.extract(ctx.request()::getHeader), admission).onSuccess(response -> {
            try {
                ctx.response().setStatusCode(202)
                        .putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                        .end(mapper.writeValueAsString(response));
            } catch (JsonProcessingException e) {
                ctx.fail(e);
            }
        }).onFailure(e -> {
            if (e instanceof Ingestion.AdmissionRefusedException refused) {
                refuseAdmission(ctx, source, refused);
            } else if (e instanceof Ingestion.BatchTooLargeException) {
                refuse(ctx, 413, StatusCode.BATCH_TOO_LARGE, e.getMessage(), "raise the limit and restart the controller; the source's outbox keeps the batch and sends it again");
            } else if (e instanceof Ingestion.QueueFullException) {
                refuse(ctx, 503, StatusCode.QUEUE_FULL, e.getMessage(), "make the cluster ready or purge its queue; the source's outbox keeps the batch and sends it again");
            } else {
                ctx.fail(e);
            }
        });
    }

    private void status(RoutingContext ctx) {
        var state = modes.current();
        var controller = controllerStatus.view();
        var targets = new EnumMap<ClusterName, StatusResponse.Target>(ClusterName.class);
        for (ClusterName cluster : ClusterName.values()) {
            TargetStats stats = store.stats(cluster);
            Verdict verdict = verdict(cluster);
            var queue = store.admission(cluster);
            var holds = ControllerStatus.holds(controller, cluster.name());
            targets.put(cluster, new StatusResponse.Target(versions.keycloak(cluster), versions.switchyard(cluster), readiness.isReady(cluster),
                    verdict.verdictName(), verdict.codes(), stats.pending(), stats.delivered(),
                    stats.failed(), stats.rejected(),
                    holds == null ? null : holds.held(), holds == null ? null : holds.holdTimeouts(), holds == null ? null : holds.holdOverflows(),
                    stats.oldestPendingSeqId().isPresent() ? stats.oldestPendingSeqId().getAsLong() : null,
                    stats.oldestPendingAcceptedAt().orElse(null), stats.inFlight(), stats.lastError(), captureStatus(cluster),
                    nodeReports.reports(cluster).stream()
                            .map(e -> new StatusResponse.Node(e.report().nodeName(), e.report().captureState(), e.report().route(), e.report().peerConfigured(),
                                    e.report().peerReachable(),
                                    e.report().cacheCluster(),
                                    e.report().view(), e.report().sharedDatabase(), e.receivedAt(), e.silent()))
                            .toList(),
                    nodeReports.summary(cluster),
                    new StatusResponse.Spill(spillDirectory.enabled(), stats.spilling(), stats.spilledBatches(), stats.spilledBytes(), stats.diskBytes(), stats.memoryBytes(),
                            stats.spillFault()),
                    queue.accepting() ? StatusResponse.Admission.ACCEPTING : StatusResponse.Admission.REFUSING, queue.refusingSince(), queue.lastRefusal(),
                    StatusResponse.Rates.of(ingestion.rates(), cluster)));
        }
        var advice = advice(state, Instant.now());
        try {
            ctx.response().putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                    .end(mapper.writeValueAsString(new StatusResponse(StatusResponse.SCHEMA_VERSION, proxyVersion, state.mode(), state.route(), state.capture(),
                            state.captureChangedAt(), cutoverRun.view(state, Instant.now()), cutoverRun.forcedCutover(), state.timeline(), targets, advice.steps(), advice.next(), preflight.last(), writes(),
                            controller, epochProof.cloneReady(), epochProof.cloneReadiness())));
        } catch (JsonProcessingException e) {
            ctx.fail(e);
        }
    }

    private StatusResponse.Writes writes() {
        StatusResponse.Rules rules = operatorRules.rules().map(r -> new StatusResponse.Rules(operatorRules.path().orElse(null), r.sha256(), operatorRules.loadedAt(),
                r.rules().stream().map(rule -> new StatusResponse.RuleView(rule.name(), rule.methods(), rule.pattern(), rule.category(),
                        rule.response() == null || rule.response().isEmpty() ? null
                                : new StatusResponse.ResponseView(rule.response().status(), rule.response().message(), rule.response().mediaType(), rule.response().body())))
                        .toList())).orElse(null);
        return new StatusResponse.Writes(ControllerStatus.unknownWrites(controllerStatus.view()), rules);
    }

    private record AdviceView(List<Advice.Step> steps, Advice.NextSwitch next) {
    }

    private AdviceView advice(StateStore.State state, Instant now) {
        var clusters = new EnumMap<ClusterName, Advice.ClusterInput>(ClusterName.class);
        var blocking = preflight.blockingChecks();
        var mismatched = blocking.stream().filter(c -> c.code() == StatusCode.VERSION_MISMATCH).map(Preflight.Check::cluster).collect(Collectors.toSet());
        var clockOff = blocking.stream().filter(c -> c.code() == StatusCode.CLOCK_DIFFERS).map(Preflight.Check::cluster).collect(Collectors.toSet());
        var batched = blocking.stream().filter(c -> c.code() == StatusCode.SESSIONS_IN_BATCHES).map(Preflight.Check::cluster).collect(Collectors.toSet());
        for (ClusterName cluster : ClusterName.values()) {
            clusters.put(cluster, new Advice.ClusterInput(readiness.isReady(cluster), captures.observed(cluster), store.stats(cluster), ingestion.backlog(cluster),
                    nodeReports.summary(cluster), mismatched.contains(cluster), cutoverRun.inFlight(cluster), clockOff.contains(cluster),
                    backlogTooLarge(cluster), batched.contains(cluster), epochProof.notEligible(cluster)));
        }
        var steps = Advice.of(state, clusters, now, Advice.ControllerInput.of(controllerStatus.view(), epochProof.cloneReady(), cutoverRun.closingUnsettled(state, now)));
        return new AdviceView(steps, Advice.nextSwitch(state, clusters, steps));
    }

    /** The unauthenticated status page (R-STA-2, R-STA-3, D-84): one of two views that the query selects, a fixed template, every value escaped, no version, error or control. */
    private void statusPage(RoutingContext ctx) {
        if (config.status().requireSecret() && !auth.matches(ctx.request().getHeader(HttpHeaders.AUTHORIZATION))) {
            minimalPage(ctx);
            return;
        }
        var current = modes.current();
        Instant now = Instant.now();
        var clusters = new ArrayList<StatusPage.Cluster>();
        var pending = new EnumMap<ClusterName, Long>(ClusterName.class);
        Level overall = Level.OK;
        for (ClusterName cluster : ClusterName.values()) {
            ObservedCapture observed = captures.observed(cluster);
            String reported = observed.report() == null ? "unknown"
                    : observed.reachable() ? observed.report().record().state().name() : "unreachable";
            TargetStats stats = store.stats(cluster);
            pending.put(cluster, stats.pending());
            Verdict verdict = verdict(cluster);
            if (verdict.level().compareTo(overall) > 0) {
                overall = verdict.level();
            }
            clusters.add(new StatusPage.Cluster(cluster, config.clusters().of(cluster).url().toString(), readiness.isReady(cluster), reported, stats, verdict,
                    store.admission(cluster), StatusResponse.Rates.of(ingestion.rates(), cluster),
                    nodeReports.summary(cluster),
                    new ReplicationSection.Cluster(nodeReports.reports(cluster), nodeReports.summary(cluster),
                            OutboxStatus.of(observed), nodeReports.progress(cluster))));
        }
        var advice = advice(current, now);
        var model = new StatusPage.Model(current.mode(), current.capture(), current.route(), cutoverRun.view(current, now), controllerStatus.view(), overall,
                clusters, advice.steps(), advice.next(), epochProof.cloneReadiness(), preflight.last(), now, pending,
                spillDirectory.enabled() ? null : config.queue().memorySize().asLongValue());
        var view = StatusPage.view(ctx.request().getParam("view"));
        sendPage(ctx, StatusPage.html(view, "off".equals(ctx.request().getParam("refresh")), model));
    }

    /** What a request without the secret sees while the page requires it (R-STA-12): the name, the logo and that the proxy runs. */
    private void minimalPage(RoutingContext ctx) {
        sendPage(ctx, """
                <!DOCTYPE html>
                <html lang="en"><head><meta charset="utf-8"><meta name="color-scheme" content="light dark"><link rel="icon" type="image/svg+xml" href="/favicon.svg"><title>Switchyard</title>
                <style>:root{--bg:#fff;--fg:#1f2328;--link:#0969da;--pre:transparent;--ok:#1a7f37;--attention:#9a6700;--problem:#cf222e}@media (prefers-color-scheme:dark){:root{--bg:#0d1117;--fg:#e6edf3;--link:#58a6ff;--pre:#161b22;--ok:#3fb950;--attention:#d29922;--problem:#ff7b72}}html{color-scheme:light dark;background:var(--bg)}body{background:var(--bg);color:var(--fg);font-family:sans-serif;margin:2em}a{color:var(--link)}pre{background:var(--pre)}</style></head>
                <body>
                <img src="%s" alt="Switchyard" width="480" height="158">
                <h1>Switchyard</h1>
                <p>The proxy runs.</p>
                </body></html>
                """.formatted(LOGO_PATH));
    }

    private static void sendPage(RoutingContext ctx, String html) {
        ctx.response()
                .putHeader(HttpHeaders.CONTENT_TYPE, "text/html; charset=utf-8")
                // the page shows the state as it is now, so no browser or intermediary serves an old copy
                .putHeader(HttpHeaders.CACHE_CONTROL, "no-store")
                .putHeader("Content-Security-Policy", "default-src 'none'; img-src 'self'; style-src 'unsafe-inline'; frame-ancestors 'none'")
                .putHeader("X-Content-Type-Options", "nosniff")
                .end(html);
    }

    enum Level { OK, Attention, Problem }

    /** The verdict of one cluster: the worst level, the code of each condition behind it, and the words of the first for the page. */
    record Verdict(Level level, List<StatusCode> codes, String reason) {
        Verdict(Level level) {
            this(level, List.of(), "");
        }

        String html() {
            return "<strong class=\"" + level + "\">" + level + "</strong>" + (reason.isEmpty() ? "" : ": " + escape(reason));
        }

        String verdictName() {
            return level.name().toUpperCase(Locale.ROOT);
        }
    }

    /**
     * Whether a cluster is fine, in words that need no secret (R-STA-8): no cause, ID or count of anything but batches;
     * the status JSON and the controller's log name the details.
     * The page and the status JSON share it (R-STA-15); the JSON names every condition by its code, the page the first in words.
     */
    private Verdict verdict(ClusterName cluster) {
        var current = modes.current();
        ObservedCapture observed = captures.observed(cluster);
        long pending = store.stats(cluster).pending();
        var codes = new ArrayList<StatusCode>();
        var reasons = new ArrayList<String>();
        Level level = Level.OK;
        String extension = versions.switchyard(cluster);
        if (extension != null && !extension.equals(proxyVersion)) {
            codes.add(StatusCode.VERSION_MISMATCH);
            reasons.add("its extension and the proxy come from different Switchyard releases; the status JSON names both");
            level = Level.Problem;
        }
        boolean needed = current.capture() == CaptureState.RECORDING || current.mode().draining() || current.mode().name().equals(cluster.name());
        // evaluated before any readiness return, so a dead letter or an entry never disappears behind another condition
        OutboxStatus outbox = OutboxStatus.of(observed);
        if (!readiness.isReady(cluster)) {
            if (!needed) {
                level = outboxConditions(cluster, observed, outbox, codes, reasons, level);
                return codes.isEmpty() ? new Verdict(Level.OK, List.of(), "not ready, not needed while Switchyard sleeps")
                        : new Verdict(level, codes, reasons.get(0));
            }
            if (codes.isEmpty()) {
                reasons.add("not ready; the status JSON and the controller's log name the cause");
            }
            codes.add(StatusCode.NOT_READY);
            outboxConditions(cluster, observed, outbox, codes, reasons, Level.Problem);
            return new Verdict(Level.Problem, codes, reasons.get(0));
        }
        CaptureState reported = observed.report() == null ? null : observed.report().record().state();
        if (current.capture() != null && reported != null && reported != current.capture()) {
            codes.add(StatusCode.CAPTURE_DIFFERS);
            reasons.add("capture state " + reported + ", desired " + current.capture());
            level = level == Level.OK ? Level.Attention : level;
        }
        var summaries = nodeReports.summary(cluster);
        if (current.capture() != null && !summaries.isEmpty()) {
            CaptureState desired = current.capture();
            boolean differ = summaries.stream().anyMatch(s -> !s.notReporting().isEmpty())
                    || nodeReports.reports(cluster).stream().anyMatch(e -> !e.silent() && e.report().captureState() != desired);
            if (differ) {
                codes.add(StatusCode.NODES_DIFFER);
                reasons.add("not all nodes report the capture state " + desired);
                level = level == Level.OK ? Level.Attention : level;
            }
        }
        if (summaries.stream().anyMatch(CacheClusterSummary::split)) {
            codes.add(StatusCode.SPLIT_VIEW);
            reasons.add("the nodes of a cache cluster report different views");
            level = level == Level.OK ? Level.Attention : level;
        }
        if (cluster == epochProof.activeSource() && Boolean.FALSE.equals(epochProof.cloneReady()) && !readiness.isReady(cluster.peer())) {
            var clone = epochProof.cloneReadiness();
            codes.add(StatusCode.CLONE_NOT_READY);
            // the reasons name members and cache clusters, which the page must not show (R-STA-13); the status JSON keeps them in cloneReadiness
            reasons.add("its database cannot be cloned yet" + (clone == null ? "" : ": " + StatusPage.cloneProgress(cluster, clone)));
            level = level == Level.OK ? Level.Attention : level;
        }
        if (epochProof.notEligible(cluster)) {
            codes.add(StatusCode.STANDBY_NOT_ELIGIBLE);
            reasons.add("it was cloned before Switchyard marked the database of " + epochProof.activeSource() + " ready to clone, so it gets no changes; rebuild it from a new clone");
            level = Level.Problem;
        }
        if (pending > 0) {
            codes.add(StatusCode.PENDING_BATCHES);
            reasons.add(pending + (pending == 1 ? " batch" : " batches") + " pending");
            level = level == Level.OK ? Level.Attention : level;
        }
        level = outboxConditions(cluster, observed, outbox, codes, reasons, level);
        return new Verdict(level, codes, reasons.isEmpty() ? "" : reasons.get(0));
    }

    /**
     * Adds a queue that refuses batches, a reason for attention (R-STA-51), then a backlog above the limit and the dead letters, both problems, and pending entries that stall,
     * a reason for attention, of the last counts that the cluster reported (R-STA-8, R-STA-47); it returns the worse level.
     */
    private Level outboxConditions(ClusterName cluster, ObservedCapture observed, OutboxStatus outbox, List<StatusCode> codes, List<String> reasons, Level level) {
        if (!store.accepting(cluster)) {
            codes.add(StatusCode.QUEUE_FULL);
            reasons.add("its queue refuses batches until it falls below three quarters of its limit; the outboxes of the sources keep the changes");
            level = level == Level.OK ? Level.Attention : level;
        }
        long limit = config.drain().maxBacklog();
        if (outbox.counts() != null && outstanding(outbox.counts()) > limit) {
            codes.add(StatusCode.BACKLOG_TOO_LARGE);
            reasons.add(backlogCount(outstanding(outbox.counts())) + " outstanding entries in the outbox, more than switchyard.drain.max-backlog of " + limit + ", refuse a switch");
            level = Level.Problem;
        }
        if (outbox.deadLetters()) {
            long count = outbox.counts().deadLetters();
            codes.add(StatusCode.OUTBOX_DEAD_LETTERS);
            reasons.add(count + (count == 1 ? " dead letter" : " dead letters") + " in the outbox");
            level = Level.Problem;
        }
        String stall = stall(cluster, observed, outbox);
        if (stall != null) {
            long count = outbox.counts().pending();
            codes.add(StatusCode.OUTBOX_PENDING);
            reasons.add(count + (count == 1 ? " entry" : " entries") + " pending in the outbox, " + stall);
            level = level == Level.OK ? Level.Attention : level;
        }
        return level;
    }

    private String stall(ClusterName cluster, ObservedCapture observed, OutboxStatus outbox) {
        long refresh = observed.report() == null ? 0 : observed.report().refreshIntervalMillis();
        return OutboxStall.reason(outbox, readiness.isReady(cluster.peer()), refresh, nodeReports.progress(cluster), System.currentTimeMillis());
    }

    /** The logo and the favicon of the status page, cached for a day, so a refresh of the page does not fetch them again (R-STA-5, R-STA-27). */
    private static void image(RoutingContext ctx, Buffer image) {
        ctx.response()
                .putHeader(HttpHeaders.CONTENT_TYPE, "image/svg+xml")
                .putHeader(HttpHeaders.CACHE_CONTROL, "public, max-age=86400, immutable")
                .putHeader("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'")
                .putHeader("X-Content-Type-Options", "nosniff")
                .end(image);
    }

    private static Buffer readImage(String name) {
        try (InputStream in = ManagementRoutes.class.getResourceAsStream("/META-INF/switchyard/" + name)) {
            if (in == null) {
                throw new IllegalStateException("The status page's image " + name + " is missing from the proxy's JAR");
            }
            return Buffer.buffer(in.readAllBytes());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private String notReady(ClusterName cluster) {
        String problem = captures.observed(cluster).problem();
        return "cluster " + cluster + " is not ready" + (problem == null ? "" : ": " + problem);
    }

    static String escape(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }

    /** The values of a cutover request, from its JSON body or, deprecated until 1.0, from its query parameters (R-PRX-87 … R-PRX-89). */
    record CutoverRequest(Mode mode, Duration drain, boolean force) {
    }

    private static final Set<String> CUTOVER_FIELDS = Set.of("mode", "drain", "force");

    /** @param warn log the deprecation of the query parameters; false when a request that waited in the entry step reads them again */
    private CutoverRequest cutoverRequest(RoutingContext ctx, String caller, boolean warn) {
        var query = CUTOVER_FIELDS.stream().filter(name -> ctx.request().getParam(name) != null).sorted().toList();
        boolean hasBody = ctx.body() != null && ctx.body().length() > 0;
        if (hasBody && !query.isEmpty()) {
            throw new IllegalArgumentException("give the cutover either as a JSON body or, deprecated, as query parameters, not both; the query has " + query);
        }
        if (hasBody) {
            JsonNode body;
            try {
                body = mapper.readTree(ctx.body().buffer().getBytes());
            } catch (IOException e) {
                throw new IllegalArgumentException("the body is not JSON, give an object such as {\"mode\":\"GREEN\"}");
            }
            if (body == null || !body.isObject()) {
                throw new IllegalArgumentException("the body is not a JSON object, give an object such as {\"mode\":\"GREEN\"}");
            }
            for (var names = body.fieldNames(); names.hasNext(); ) {
                String name = names.next();
                if (!CUTOVER_FIELDS.contains(name)) {
                    throw new IllegalArgumentException("unknown field \"" + name + "\", give mode, drain and force");
                }
            }
            JsonNode mode = body.path("mode");
            JsonNode drain = body.path("drain");
            JsonNode force = body.path("force");
            if (!mode.isMissingNode() && !mode.isTextual()) {
                throw new IllegalArgumentException("mode must be a string such as \"GREEN\"");
            }
            if (!drain.isMissingNode() && !drain.isTextual()) {
                throw new IllegalArgumentException("drain must be a string such as \"300s\" or \"0s\"");
            }
            if (!force.isMissingNode() && !force.isBoolean()) {
                throw new IllegalArgumentException("force must be true or false");
            }
            return new CutoverRequest(mode(mode.isMissingNode() ? null : mode.asText()), drain(drain.isMissingNode() ? null : drain.asText()),
                    force.asBoolean(false));
        }
        String forceParam = ctx.request().getParam("force");
        if (forceParam != null && !forceParam.equals("true") && !forceParam.equals("false")) {
            throw new IllegalArgumentException("invalid force, give true or false");
        }
        var request = new CutoverRequest(mode(ctx.request().getParam("mode")), drain(ctx.request().getParam("drain")), "true".equals(forceParam));
        if (warn) {
            LOG.warnf("Cutover by %s uses the query parameters of /q/switchyard/cutover, which are deprecated and removed in 1.0; send the JSON body %s instead",
                    caller, cutoverBody(request.mode(), ctx.request().getParam("drain"), request.force()));
        }
        return request;
    }

    private static Mode mode(String value) {
        try {
            return Mode.valueOf(String.valueOf(value));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("missing or unknown mode");
        }
    }

    private Duration drain(String value) {
        try {
            Duration drain = value == null ? config.drain().time() : DurationConverter.parseDuration(value);
            if (drain == null || drain.isNegative()) {
                throw new IllegalArgumentException("negative or empty");
            }
            return drain;
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("invalid drain time, give a duration such as 300s or 0s");
        }
    }

    static String cutoverBody(Mode mode, String drain, boolean force) {
        return "{\"mode\":\"" + mode.name() + "\"" + (drain == null ? "" : ",\"drain\":\"" + drain + "\"") + (force ? ",\"force\":true" : "") + "}";
    }

    private void cutover(RoutingContext ctx) {
        synchronized (cutoverRun.stateChange()) {
            changeMode(ctx, null);
        }
    }

    /** @param entered the mode the request saw when it entered the entry step, or {@code null} for a request that did not wait; a request that waited applies only to that mode, checks the refusals again and skips the entry step */
    private void changeMode(RoutingContext ctx, Mode entered) {
        changeMode(ctx, entered, null);
    }

    /** @param entry the entry that the request passed, whose forced outbox entries a forced cutover records, or null */
    private void changeMode(RoutingContext ctx, Mode entered, SwitchEntry.Entry entry) {
        Instant requestedAt = cutoverRun.now();
        String caller = caller(ctx);
        CutoverRequest request;
        try {
            request = cutoverRequest(ctx, caller, entered == null);
        } catch (IllegalArgumentException e) {
            reject(ctx, e.getMessage());
            return;
        }
        Mode next = request.mode();
        if (next.draining()) {
            reject(ctx, "the mode " + next + " cannot be requested, request " + Routing.defaultCluster(next) + " instead");
            return;
        }
        Duration drain = request.drain();
        boolean force = request.force();
        Mode current = modes.current().mode();
        boolean starts = !current.draining();
        Refusal refusal = new Refusal(ctx, "Cutover", caller, current + " -> " + next);
        if (entered == null && cutoverRun.entering() != null) {
            refusal.conflict(StatusCode.ENTRY_STEP_RUNNING, "the entry step of another cutover request toward " + cutoverRun.entering() + " is running",
                    "wait for that request to finish, read the status, then request again");
            return;
        }
        if (entered == null && cutoverRun.routeChangeWaiting()) {
            refusal.conflict(StatusCode.ROUTE_CHANGE_RUNNING, ROUTE_CHANGE_WAITS, WAIT_THEN_REQUEST);
            return;
        }
        if (entered != null && entered != current) {
            refusal.conflict(StatusCode.MODE_CHANGED_CONCURRENTLY, "the mode changed concurrently, now " + current, "read the status and request again");
            return;
        }
        boolean checksCutover = starts && CutoverCheck.ALLOWED.getOrDefault(current, Set.of()).contains(next);
        if (checksCutover) {
            cutoverRun.refreshCaptureReports();
        }
        Preflight.Result preflightResult = checksCutover ? preflight.run() : null;
        var refusals = CutoverCheck.refusals(current, next, readiness::isReady, captures::observed, nodeReports::summary,
                c -> CutoverCheck.spillRefusal(store.stats(c)), c -> !force && backlogTooLarge(c), epochProof::notEligible);
        if (preflightResult != null && refuseBlockingChecks(refusal, preflightResult)) {
            return;
        }
        // a drain from the direct route first hands the nodes over to the proxy, which the entry step waits for (R-PRX-111)
        boolean handover = entered == null && CutoverCheck.canStartHandover(current, next, modes.current().route(), refusals);
        if (!handover && !refusals.isEmpty()) {
            var first = refusals.get(0);
            ClusterName cluster = first.cluster();
            switch (first.code()) {
                case TRANSITION_NOT_ALLOWED -> refusal.conflict(StatusCode.TRANSITION_NOT_ALLOWED, "transition " + current + " -> " + next + " is not allowed",
                        "request one of the allowed modes: " + CutoverCheck.ALLOWED.getOrDefault(current, Set.of()).stream().map(Mode::name).sorted().toList());
                case CLUSTER_NOT_READY -> refusal.conflict(StatusCode.CLUSTER_NOT_READY, notReady(cluster),
                        "start cluster " + cluster + " and wait until it is ready, then request again");
                case CLUSTER_NOT_RECORDING -> refusal.conflict(StatusCode.CLUSTER_NOT_RECORDING, "cluster " + cluster + " reports the capture state "
                        + captures.observed(cluster).report().record().state() + ", not RECORDING",
                        "wake Switchyard on cluster " + cluster + " and wait one capture refresh interval, then request again");
                case SPILL_FAULT -> refusal.conflict(StatusCode.SPILL_FAULT, "the spill of cluster " + cluster + " cannot be read: " + store.stats(cluster).spillFault().cause(),
                        "inspect the controller's log, correct the cause, then restart the controller, then request again");
                case BACKLOG_SPILLED -> {
                    TargetStats spilled = store.stats(cluster);
                    refusal.conflict(StatusCode.BACKLOG_SPILLED, "cluster " + cluster + " has " + spilled.spilledBatches() + " spilled batches",
                            "wait until the status shows no spill for " + cluster + ", then request again");
                }
                case BACKLOG_TOO_LARGE -> refusal.conflict(StatusCode.BACKLOG_TOO_LARGE, backlogReason(cluster, reportedOutstanding(cluster)), BACKLOG_NEXT);
                case STANDBY_NOT_ELIGIBLE -> refusal.conflict(StatusCode.STANDBY_NOT_ELIGIBLE, NOT_ELIGIBLE_REASON.formatted(cluster, epochProof.activeSource()),
                        NOT_ELIGIBLE_NEXT.formatted(cluster));
                case ROUTE_NOT_PROXY -> refusal.conflict(StatusCode.ROUTE_NOT_PROXY, "the capture record of cluster " + cluster + " names the route "
                        + captures.observed(cluster).report().record().route().wireValue() + ", not proxy",
                        "wait one capture refresh interval, or choose the route proxy with POST /q/switchyard/route, then request again");
                case NODE_NOT_RECORDING -> refusal.conflict(StatusCode.NODE_NOT_RECORDING, "cluster " + cluster
                        + " has nodes that do not record or do not report: "
                        + String.join(", ", nodeReports.summary(cluster).stream().flatMap(s -> s.nodesNotRecording().stream()).sorted().distinct().toList()),
                        "wake Switchyard on cluster " + cluster + ", start or fix those nodes, wait until they report RECORDING, then request again");
                default -> throw new IllegalStateException("unexpected refusal " + first.code());
            }
            return;
        }
        if (starts && entered == null) {
            enterEntryStep(ctx, refusal, caller, current, next, requestedAt, handover, force);
            return;
        }
        Mode result;
        Instant deadline = null;
        boolean drains = starts || Routing.defaultCluster(current).name().equals(next.name());
        List<QueuedBatch> forcedBatches = force && drains ? cutoverRun.pendingBatches(Routing.defaultCluster(next)) : null;
        Long forcedPending = forcedBatches == null ? null : (long) forcedBatches.size();
        try {
            boolean done;
            Optional<String> uncommitted;
            if (starts) {
                result = Mode.valueOf("DRAINING_TO_" + next.name());
                deadline = cutoverRun.deadlineIn(drain);
                uncommitted = decisions.commit(result, CaptureState.RECORDING, deadline, false);
            } else if (Routing.defaultCluster(current).name().equals(next.name())) {
                result = current;
                deadline = cutoverRun.deadlineIn(drain);
                uncommitted = decisions.commit(current, CaptureState.RECORDING, deadline, false);
            } else {
                result = next;
                uncommitted = decisions.commit(next, CaptureState.RECORDING, null, false);
            }
            if (uncommitted.isPresent()) {
                LOG.warnf("Cutover by %s refused: %s -> %s: %s; the previous mode stays", caller, current, next, uncommitted.get());
                refuse(ctx, 503, StatusCode.DECISION_NOT_COMMITTED, uncommitted.get(), "check that the cluster is ready and reachable from the controller, then request again");
                return;
            }
            if (starts) {
                done = modes.compareAndSet(current, result, "cutover", caller, cutoverRun.counters(), deadline, forcedPending);
            } else if (Routing.defaultCluster(current).name().equals(next.name())) {
                done = modes.moveDrainDeadline(current, deadline, "cutover", caller, forcedPending);
            } else {
                done = cutoverRun.coordination().returnFromDrain(current, next, caller, cutoverRun.counters());
            }
            if (!done) {
                refusal.conflict(StatusCode.MODE_CHANGED_CONCURRENTLY, "the mode changed concurrently, now " + modes.current().mode(), "read the status and request again");
                return;
            }
        } catch (StateStore.StateWriteException e) {
            LOG.errorf("Cutover by %s refused: %s -> %s: %s; the previous mode stays; restore the writable state volume", caller, current, next, e.getMessage());
            refuse(ctx, 503, StatusCode.STATE_FILE_NOT_WRITABLE, e.getMessage(), "make the state directory writable and request again");
            return;
        }
        if (forcedBatches != null) {
            cutoverRun.recordForced(caller, Routing.defaultCluster(next), forcedBatches, entry == null ? Map.of() : entry.forced());
        } else if (drains) {
            cutoverRun.clearForced();
        }
        if (starts) {
            LOG.infof("Cutover by %s: %s -> %s, the drain ends at %s", caller, current, result, deadline);
        } else if (deadline != null) {
            LOG.infof("Cutover by %s: the drain %s now ends at %s", caller, current, deadline);
        } else {
            LOG.infof("Cutover by %s: %s -> %s", caller, current, result);
        }
        var body = new LinkedHashMap<String, Object>();
        body.put("mode", result);
        if (deadline != null) {
            body.put("drainDeadline", deadline);
        }
        try {
            ctx.response().putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                    .end(mapper.writeValueAsString(body));
        } catch (JsonProcessingException e) {
            ctx.fail(e);
        }
    }

    /**
     * The entry step of a request that starts a cutover or rollback (R-PRX-111, R-PRX-153, R-PRX-156, R-DLV-12, R-DLV-13), answered without blocking:
     * hands the nodes over to the proxy route if needed, takes and checks the entry cuts of both sources within the same deadline, waits until the
     * batches queued toward the target then are applied or failed unless forced, and commits the switch only if the entry still holds under the lock.
     * A forced request passes a queue that refuses batches, the outbox entries that the controller has not accepted and the queued batches, but never the epoch, the answers of the
     * sources or their unacknowledged failures (R-PRX-162).
     * Call it under {@link CutoverRun#stateChange()}.
     */
    private void enterEntryStep(RoutingContext ctx, Refusal refusal, String caller, Mode current, Mode next, Instant requestedAt,
            boolean handover, boolean force) {
        ClusterName target = Routing.defaultCluster(next);
        String epoch = cutoverRun.epoch();
        if (epoch == null) {
            refusal.conflict(StatusCode.CLUSTER_NOT_RECORDING, "no recording epoch is established",
                    "wake Switchyard and wait until the status shows both clusters RECORDING, then request again");
            return;
        }
        if (!force && !store.accepting(target)) {
            refuseEntry(refusal, caller, next, StatusCode.QUEUE_FULL, store.stats(target).pending(), "the queue toward " + target
                    + " refuses batches until it falls below three quarters of its limit, so a switch would keep waiting for it",
                    "read the status for the health of " + target + ", wait until its queue accepts batches again, then request again, or force the cutover with \"force\": true");
            return;
        }
        Set<Long> queuedNow = force ? Set.of() : queuedToward(target);
        if (!queuedNow.isEmpty() && cutoverRun.hasTooOldBatch(target, requestedAt)) {
            refuseEntry(refusal, caller, next, StatusCode.BACKLOG_TOO_OLD, queuedNow.size(), "a batch queued for " + target
                    + " was accepted more than " + CutoverRun.ENTRY_LIMIT.toSeconds() + " seconds ago, " + queuedNow.size() + " batches are pending",
                    "read the status for the health of " + target + ", wait until its queue shrinks, then request again, or force the cutover with \"force\": true");
            return;
        }
        cutoverRun.beginEntry(target);
        if (handover) {
            decisions.pass();
        }
        var wait = new EntryWait(handover);
        long deadline = System.nanoTime() + cutoverRun.entryLimit().toNanos();
        if (!handover) {
            wait.cuts = enterCuts(epoch, target, force, deadline);
        }
        vertx.setPeriodic(ENTRY_POLL_MILLIS, timer -> {
            boolean gone = ctx.response().closed();
            if (!gone && wait.handover) {
                wait.unmet = RouteHandover.unmet(captures::observed, nodeReports::reports);
                if (wait.unmet.isEmpty()) {
                    wait.handover = false;
                    wait.cuts = enterCuts(epoch, target, force, deadline);
                }
            }
            boolean handingOver = !gone && wait.handover;
            if (!gone && !handingOver && wait.entry == null) {
                var cuts = wait.cuts.toCompletableFuture();
                if (!cuts.isDone()) {
                    return;
                }
                wait.entry = cuts.join();
                wait.queued = wait.entry.entered() && !force ? queuedToward(target) : Set.of();
            }
            RouteHandover.Unmet unmet = wait.unmet;
            SwitchEntry.Entry entry = wait.entry;
            Set<Long> queued = wait.queued;
            boolean entered = entry != null && entry.entered();
            long remaining = gone || !entered ? 0 : cutoverRun.stillOpen(target, queued);
            if ((remaining > 0 || handingOver) && System.nanoTime() < deadline) {
                return;
            }
            vertx.cancelTimer(timer);
            vertx.<Void>executeBlocking(() -> {
                boolean committed = false;
                SwitchEntry.Entry held = entry;
                try {
                    synchronized (cutoverRun.stateChange()) {
                        if (gone) {
                            cutoverRun.endEntry();
                            LOG.warnf("Cutover by %s to %s abandoned: the caller closed the connection during the entry step", caller, next);
                            if (held == null && wait.cuts != null) {
                                wait.cuts.thenCompose(late -> cutoverRun.switchEntry().close(late, false));
                            }
                        } else if (handingOver) {
                            cutoverRun.endEntry();
                            refuseEntry(refusal, caller, next, StatusCode.ROUTE_NOT_PROXY, queuedToward(target).size(),
                                    "the route was not confirmed on every capture record and live node within " + cutoverRun.entryLimit().toSeconds()
                                            + " seconds: " + unmet.describe(),
                                    "check that both capture endpoints and their nodes are reachable, wait until each live node reports the route proxy, then request again");
                        } else if (!entered) {
                            cutoverRun.endEntry();
                            refuseEntered(refusal, caller, next, entry);
                        } else if (remaining > 0) {
                            cutoverRun.endEntry();
                            refuseEntry(refusal, caller, next, StatusCode.BACKLOG, remaining, remaining + " of the " + queued.size()
                                    + " batches queued for " + target + " at the request were not applied within " + cutoverRun.entryLimit().toSeconds() + " seconds",
                                    "read the status for the queue of " + target + ", wait until its queue shrinks, then request again, or force the cutover with \"force\": true");
                        } else {
                            SwitchEntry.Entry checked = cutoverRun.switchEntry().recheckNow(entry);
                            try {
                                if (!checked.entered()) {
                                    refuseEntered(refusal, caller, next, checked);
                                } else {
                                    changeMode(ctx, current, entry);
                                    committed = modes.current().mode() != current;
                                }
                            } finally {
                                cutoverRun.endEntry();
                            }
                        }
                    }
                } finally {
                    if (held != null && held.entered()) {
                        cutoverRun.switchEntry().close(held, committed);
                    }
                }
                return null;
            }, false).onFailure(e -> {
                LOG.warnf(e, "Cutover by %s to %s failed after the entry step", caller, next);
                if (!ctx.response().ended()) {
                    ctx.fail(e);
                }
            });
        });
    }

    private CompletionStage<SwitchEntry.Entry> enterCuts(String epoch, ClusterName target, boolean force, long deadline) {
        var reported = new EnumMap<ClusterName, Long>(ClusterName.class);
        for (ClusterName source : ClusterName.values()) {
            Long count = reportedOutstanding(source);
            if (count != null) {
                reported.put(source, count);
            }
        }
        CompletionStage<SwitchEntry.Entry> stage;
        try {
            stage = cutoverRun.switchEntry().enter(epoch, reported, target, force, deadline);
        } catch (RuntimeException e) {
            stage = CompletableFuture.failedFuture(e);
        }
        return stage.exceptionally(e -> SwitchEntry.Entry.refused(SwitchEntry.Refusal.UNAVAILABLE, null, null, null, null, String.valueOf(e)));
    }

    private static final String NOT_ELIGIBLE_REASON = "cluster %s records the recording epoch, but was cloned before Switchyard marked the database of %s ready to clone,"
            + " so it gets no changes";
    private static final String NOT_ELIGIBLE_NEXT = "rebuild cluster %s from a new clone of the serving cluster's database, then request again";

    private static final String BACKLOG_NEXT = "wait until the status shows the outbox of that cluster below the limit, or raise switchyard.drain.max-backlog,"
            + " then request again, or force the cutover with \"force\": true";

    private String backlogReason(ClusterName cluster, Long count) {
        return "cluster " + cluster + " has " + backlogCount(count) + " outstanding entries in its outbox, more than switchyard.drain.max-backlog of " + config.drain().maxBacklog();
    }

    // R-STA-43: a cluster counts its outbox only up to one more than the limit, so that count says no more than "above the limit"
    private String backlogCount(Long count) {
        long limit = config.drain().maxBacklog();
        return count != null && count == limit + 1 ? "more than " + limit : String.valueOf(count);
    }

    /** Refuses a request whose entry the sources or the controller's queues refused (R-PRX-153, R-PRX-154, R-PRX-162); traffic stays unchanged. */
    private void refuseEntered(Refusal refusal, String caller, Mode next, SwitchEntry.Entry entry) {
        ClusterName source = entry.source();
        ClusterName target = Routing.defaultCluster(next);
        long pending = queuedToward(target).size();
        switch (entry.refusal()) {
            case BACKLOG_TOO_LARGE -> refuseEntry(refusal, caller, next, StatusCode.BACKLOG_TOO_LARGE, pending, backlogReason(source, entry.count()), BACKLOG_NEXT);
            case NEGATIVE_PENDING -> refuseEntry(refusal, caller, next, StatusCode.FAILURE_NOT_ACKNOWLEDGED, pending, "cluster " + source + " has " + entry.count()
                    + " failed deliveries that it has not acknowledged yet",
                    "wait until cluster " + source + " sends them again, check the controller's logs for why they failed, then request again");
            case EPOCH -> refuseEntry(refusal, caller, next, StatusCode.CLUSTER_NOT_RECORDING, pending, "cluster " + source + " does not record the established epoch",
                    "wake Switchyard on cluster " + source + " and wait until its nodes report RECORDING, then request again");
            case BLOCKED, INCOMPLETE -> refuseEntry(refusal, caller, next, StatusCode.OUTBOX_NOT_ACCEPTED, pending,
                    entry.blocker() == null ? "cluster " + source + " has more outstanding outbox entries than the entry reads within "
                            + cutoverRun.entryLimit().toSeconds() + " seconds"
                            : "the outbox entry " + LogValues.quote(entry.blocker().obligationId(), 64) + " of realm " + LogValues.quote(entry.blocker().realmId(), 64)
                                    + " on cluster " + source + " has not reached the controller (" + entry.blocker().state() + ") within "
                                    + cutoverRun.entryLimit().toSeconds() + " seconds",
                    "wait while cluster " + source + " sends it again, check its logs and its connection to the controller, then request again,"
                            + " or force the cutover with \"force\": true and resync what it passes");
            case UNAVAILABLE -> refuseEntry(refusal, caller, next, StatusCode.CLUSTER_NOT_READY, pending, (source == null ? "a cluster" : "cluster " + source)
                    + " did not answer the entry: " + LogValues.quote(String.valueOf(entry.reason()), 256),
                    "make " + (source == null ? "both clusters" : "cluster " + source) + " reachable and ready for the controller, then request again");
            case REPLACED -> refuseEntry(refusal, caller, next, StatusCode.QUEUE_CHANGED, pending, "the queue toward " + source.peer()
                    + " was replaced during the entry", "read the status, then request again");
        }
    }

    private Set<Long> queuedToward(ClusterName target) {
        return cutoverRun.pendingBatches(target).stream().map(QueuedBatch::seqId).collect(Collectors.toSet());
    }

    /** What the polling of an entry step waits for: the handover to the proxy route first, then the entry cuts, then the batches queued when they cleared. */
    private static final class EntryWait {
        volatile Set<Long> queued = Set.of();
        volatile boolean handover;
        volatile RouteHandover.Unmet unmet = new RouteHandover.Unmet(List.of());
        volatile CompletionStage<SwitchEntry.Entry> cuts;
        volatile SwitchEntry.Entry entry;

        EntryWait(boolean handover) {
            this.handover = handover;
        }
    }

    private void refuseEntry(Refusal refusal, String caller, Mode next, StatusCode code, long pending, String reason,
            String nextStep) {
        try {
            modes.recordRefusal(next, caller, pending);
        } catch (StateStore.StateWriteException e) {
            LOG.errorf("The timeline cannot record the refusal of the cutover by %s: %s; restore the writable state volume", caller, e.getMessage());
        }
        refusal.conflict(code, reason, nextStep);
    }

    /**
     * Refuses a wake or the start of a cutover while an extension runs another Switchyard version than the proxy (R-STA-10), a node's clock differs from the proxy's
     * (R-PRE-17) or a node writes user sessions in batches (R-PRE-20); the other checks block nothing (DV-2, D-276).
     */
    private static boolean refuseBlockingChecks(Refusal refusal, Preflight.Result result) {
        var blocking = CaptureOperations.blocking(result);
        blocking.ifPresent(b -> refusal.conflict(b.code(), b.reason(), b.next()));
        return blocking.isPresent();
    }

    private void runPreflight(RoutingContext ctx) {
        try {
            ctx.response().putHeader(HttpHeaders.CONTENT_TYPE, "application/json").end(mapper.writeValueAsString(preflight.run()));
        } catch (JsonProcessingException e) {
            ctx.fail(e);
        }
    }

    /**
     * The source's outstanding obligations of the epoch, pending and dead letters, which the backlog limit counts (R-PRX-162); one more than
     * the limit when the cluster stopped counting there (R-STA-43).
     */
    static long outstanding(OutboxSummary counts) {
        return counts.outstanding();
    }

    /** The outstanding obligations that the nodes of the cluster reported last, or null when unknown. */
    private Long reportedOutstanding(ClusterName cluster) {
        OutboxSummary outbox = captures.observed(cluster).outbox();
        return outbox == null ? null : outstanding(outbox);
    }

    private boolean backlogTooLarge(ClusterName cluster) {
        Long count = reportedOutstanding(cluster);
        return count != null && count > config.drain().maxBacklog();
    }

    private StatusResponse.Outbox outbox(OutboxSummary outbox, long now) {
        OutboxSummary.Crossings crossings = outbox.crossings();
        boolean capped = outbox.outstandingCapped() || outbox.deadLettersCapped() || outbox.capped(crossings.parkedGroups()) || outbox.capped(crossings.receipts())
                || outbox.capped(crossings.listedAttempts());
        return new StatusResponse.Outbox(outbox.pending(), outbox.deadLetters(), outbox.oldestCreatedAt() == null ? null : Math.max(0, now - outbox.oldestCreatedAt()),
                config.drain().maxBacklog(), capped ? Boolean.TRUE : null, crossings.parkedGroups(),
                crossings.oldestParkedAt() == null ? null : Math.max(0, now - crossings.oldestParkedAt()), crossings.receipts(), crossings.listedAttempts());
    }

    private StatusResponse.Capture captureStatus(ClusterName cluster) {
        ObservedCapture observed = captures.observed(cluster);
        CaptureReport report = observed.report();
        OutboxStatus status = OutboxStatus.of(observed);
        OutboxSummary outbox = status.counts();
        long now = System.currentTimeMillis();
        var counts = outbox == null ? null : outbox(outbox, now);
        if (report == null || !observed.reachable()) {
            return new StatusResponse.Capture(false, null, null, null, null, counts, status.state(), progress(cluster, outbox));
        }
        return new StatusResponse.Capture(observed.reachable(), report.record().state(), report.stored(), report.ageMillis(),
                report.refreshIntervalMillis(), counts, status.state(), progress(cluster, outbox));
    }

    private StatusResponse.Progress progress(ClusterName cluster, OutboxSummary outbox) {
        var progress = nodeReports.progress(cluster);
        boolean none = outbox != null && progress.noConfirmations(outbox.pending());
        return new StatusResponse.Progress(progress.trend(), progress.committedPerSecond(), progress.confirmedPerSecond(), progress.intervalMillis(),
                none ? Boolean.TRUE : null, progress.unknown().isEmpty() ? null : progress.unknown());
    }

    // not under the state-change boundary as a whole: the change and its resumption take it themselves, and the push queued by the change needs it
    private void capture(RoutingContext ctx) {
        changeCapture(ctx);
    }

    /**
     * Reports a proxy as safely gone (R-PRX-126): the operator names the instance, incarnation and registration counter they fenced and confirms the fence with
     * {@code "externallyFenced":true}; a request for a different incarnation or an active registration with another counter excludes nobody.
     * It answers {@code 200} with {@code {"outcome":"OK","value":counter}} (also when repeated), {@code 409} with the refusing outcome, {@code 400} for a malformed body
     * and {@code 503} when the fence cannot be persisted, in which case the member stays active.
     */
    private void fence(RoutingContext ctx) {
        String caller = caller(ctx);
        String instance;
        String incarnation;
        long counter;
        boolean confirmed;
        try {
            JsonNode body = mapper.readTree(ctx.body().buffer().getBytes());
            instance = fenceName(body, "instanceId");
            incarnation = fenceName(body, "incarnationId");
            JsonNode number = body.path("registrationCounter");
            if (!number.isIntegralNumber() || !number.canConvertToLong() || number.asLong() < 0) {
                throw new IllegalArgumentException("registrationCounter");
            }
            counter = number.asLong();
            JsonNode confirmation = body.path("externallyFenced");
            if (!confirmation.isMissingNode() && !confirmation.isBoolean()) {
                throw new IllegalArgumentException("externallyFenced");
            }
            confirmed = confirmation.asBoolean(false);
        } catch (IOException | RuntimeException e) {
            reject(ctx, "missing or malformed instanceId, incarnationId, registrationCounter or externallyFenced");
            return;
        }
        String proxy = LogValues.quote(instance, MAX_NAME_CHARS) + " (" + LogValues.quote(incarnation, MAX_NAME_CHARS) + ", registration " + counter + ")";
        ProxyMembership.Result result;
        try {
            synchronized (cutoverRun.stateChange()) {
                result = membership.fence(instance, incarnation, counter, caller, confirmed);
            }
        } catch (StateStore.StateWriteException e) {
            LOG.errorf("Fence of proxy %s by %s cannot be persisted: %s; the member stays active; restore the writable state volume", proxy, caller, e.getMessage());
            refuse(ctx, 503, StatusCode.STATE_FILE_NOT_WRITABLE, e.getMessage(), "make the state directory writable and request again");
            return;
        }
        if (result.ok()) {
            LOG.infof("Proxy %s reported as safely gone by %s", proxy, caller);
            try {
                captureOperations.resume();
            } catch (RuntimeException e) {
                LOG.debugf("Resuming the capture operation after a fence failed: %s", e.toString());
            }
        } else {
            LOG.warnf("Fence of proxy %s by %s refused: %s", proxy, caller, result.outcome());
        }
        ctx.response().setStatusCode(ControllerProtocol.status(result)).putHeader(HttpHeaders.CONTENT_TYPE, "application/json").end(ControllerProtocol.body(result));
    }

    private static String fenceName(JsonNode body, String field) {
        JsonNode value = body.path(field);
        if (!value.isTextual() || value.asText().isBlank() || value.asText().length() > MAX_NAME_CHARS) {
            throw new IllegalArgumentException(field);
        }
        return value.asText();
    }

    private void changeCapture(RoutingContext ctx) {
        String caller = caller(ctx);
        CaptureState next;
        try {
            next = CaptureState.valueOf(mapper.readTree(ctx.body().buffer().getBytes()).path("state").asText());
        } catch (IOException | RuntimeException e) {
            reject(ctx, "missing or unknown state");
            return;
        }
        CaptureState previous = modes.current().capture();
        Refusal refusal = new Refusal(ctx, "Capture change", caller, previous + " -> " + next);
        CaptureChange.Outcome<CaptureOperations.Refused> outcome;
        try {
            outcome = captureOperations.change(next, caller);
        } catch (StateStore.StateWriteException e) {
            LOG.errorf("Capture change by %s refused: %s -> %s: %s; the previous state stays; restore the writable state volume", caller, previous, next, e.getMessage());
            refuse(ctx, 503, StatusCode.STATE_FILE_NOT_WRITABLE, e.getMessage(), "make the state directory writable and request again");
            return;
        }
        if (outcome.refused()) {
            refusal.conflict(outcome.refusal().code(), outcome.refusal().reason(), outcome.refusal().next());
            return;
        }
        CaptureBarrier.Result result = outcome.result();
        if (result.kind() == CaptureBarrier.Kind.RETURN_PENDING) {
            refusal.conflict(StatusCode.PROXY_NOT_APPLIED, "known proxies have not applied the return from the drain: " + String.join(", ", result.blockers()),
                    "wait until they apply it or are removed, then request again");
            return;
        }
        LOG.infof("Capture change by %s: %s -> %s", caller, outcome.previous(), next);
        // the push is awaited outside the state-change boundary; the release of a stop is persisted by the evaluation that follows
        if (result.push() != null) {
            try {
                result.push().toCompletableFuture().get(config.readiness().timeout().toMillis() + 1000, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException | TimeoutException e) {
                LOG.debugf("Waiting for the capture endpoints failed: %s", e.toString());
            }
            try {
                result = captureOperations.resume().result();
            } catch (StateStore.StateWriteException e) {
                LOG.warnf("The freeze release after the capture change by %s is not persisted yet: %s; it is tried again", caller, e.getMessage());
            }
        }
        var targets = new EnumMap<ClusterName, StatusResponse.Capture>(ClusterName.class);
        for (ClusterName cluster : ClusterName.values()) {
            targets.put(cluster, captureStatus(cluster));
        }
        boolean pending = result.kind() == CaptureBarrier.Kind.PENDING || result.kind() == CaptureBarrier.Kind.STOPPING;
        CapturePending waiting = pending ? new CapturePending(result.kind() == CaptureBarrier.Kind.PENDING ? CaptureState.RECORDING : CaptureState.SLEEPING,
                result.blockers()) : null;
        try {
            ctx.response().setStatusCode(pending ? 202 : 200).putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                    .end(mapper.writeValueAsString(new CaptureResponse(modes.current().capture(), waiting, targets)));
        } catch (JsonProcessingException e) {
            ctx.fail(e);
        }
    }

    /** The proxies a pending start waits for, or the clusters a pending stop waits for. */
    record CapturePending(CaptureState target, List<String> blockers) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record CaptureResponse(CaptureState capture, CapturePending pending, Map<ClusterName, StatusResponse.Capture> targets) {
    }

    private void route(RoutingContext ctx) {
        synchronized (cutoverRun.stateChange()) {
            changeRoute(ctx);
        }
    }

    private static final String ROUTE_CHANGE_WAITS = "a choice of the route direct waits for the nodes to report it";
    private static final String WAIT_THEN_REQUEST = "wait for that request to finish, read the status, then request again";

    private void changeRoute(RoutingContext ctx) {
        String caller = caller(ctx);
        CaptureRoute next;
        try {
            JsonNode route = mapper.readTree(ctx.body().buffer().getBytes()).get("route");
            if (route == null || !route.isTextual()) {
                throw new IllegalArgumentException("no route");
            }
            next = CaptureRoute.fromWireValue(route.asText());
        } catch (IOException | RuntimeException e) {
            reject(ctx, "missing or unknown route, use proxy or direct");
            return;
        }
        CaptureRoute previous = modes.current().route();
        if (cutoverRun.routeChangeWaiting()) {
            new Refusal(ctx, "Route change", caller, previous + " -> " + next).conflict(StatusCode.ROUTE_CHANGE_RUNNING, ROUTE_CHANGE_WAITS, WAIT_THEN_REQUEST);
            return;
        }
        if (next == CaptureRoute.DIRECT) {
            var unmet = RouteCheck.directRefusals(readiness::isReady, nodeReports::reports, nodeReports::summary);
            if (!unmet.isEmpty()) {
                LOG.warnf("Route change by %s refused: %s -> %s: %s", caller, previous, next,
                        unmet.stream().map(RouteCheck.Unmet::describe).collect(Collectors.joining("; ")));
                var nodes = new JsonArray();
                unmet.forEach(u -> nodes.add(u.describe()));
                ctx.response().setStatusCode(409).putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                        .end(new JsonObject().put("code", StatusCode.ROUTE_NOT_READY.name())
                                .put("reason", "the direct route needs both clusters ready and every node reaching the other cluster")
                                .put("nodes", nodes)
                                .put("next", "check that the extension's peer-url of each cluster leads to the other cluster, wait for the next node reports, and request again")
                                .encode());
                return;
            }
        }
        if (next != previous) {
            try {
                modes.setRoute(next);
            } catch (StateStore.StateWriteException e) {
                LOG.errorf("Route change by %s refused: %s -> %s: %s; the previous route stays; restore the writable state volume", caller, previous, next, e.getMessage());
                refuse(ctx, 503, StatusCode.STATE_FILE_NOT_WRITABLE, e.getMessage(), "make the state directory writable and request again");
                return;
            }
            cutoverRun.advanceRouteSwitch();
            // the answer waits for the nodes to report direct; a drain or an entry step takes effect after it (R-PRX-114)
            if (next == CaptureRoute.DIRECT && cutoverRun.entering() == null && !modes.current().mode().draining()) {
                waitForDirect(ctx, caller, previous);
                return;
            }
            LOG.infof("Route change by %s: %s -> %s", caller, previous, next);
        }
        answerRoute(ctx, next);
    }

    private void answerRoute(RoutingContext ctx, CaptureRoute next) {
        pushAndWait();
        var targets = new EnumMap<ClusterName, StatusResponse.Capture>(ClusterName.class);
        for (ClusterName cluster : ClusterName.values()) {
            targets.put(cluster, captureStatus(cluster));
        }
        try {
            ctx.response().putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                    .end(mapper.writeValueAsString(new RouteResponse(next, targets)));
        } catch (JsonProcessingException e) {
            ctx.fail(e);
        }
    }

    /** Commits the route in use and reads both clusters; call it under {@link CutoverRun#stateChange()}. */
    private void pushAndWait() {
        decisions.passNow();
    }

    /**
     * Waits without blocking until the nodes are confirmed on {@code direct}, then answers; at the bound of the entry step, or when the caller
     * closed the connection, it writes {@code proxy} back and refuses with the nodes it waited for (R-PRX-114).
     * Call it under {@link CutoverRun#stateChange()}.
     */
    private void waitForDirect(RoutingContext ctx, String caller, CaptureRoute previous) {
        cutoverRun.beginRouteChange();
        long deadline = System.nanoTime() + cutoverRun.entryLimit().toNanos();
        vertx.setPeriodic(ENTRY_POLL_MILLIS, timer -> {
            boolean gone = ctx.response().closed();
            cutoverRun.advanceRouteSwitch();
            if (cutoverRun.routeSwitch() != CutoverRun.RouteSwitch.DIRECT && !gone && System.nanoTime() < deadline) {
                return;
            }
            vertx.cancelTimer(timer);
            vertx.<Void>executeBlocking(() -> {
                synchronized (cutoverRun.stateChange()) {
                    try {
                        finishDirectChoice(ctx, caller, previous, gone);
                    } finally {
                        cutoverRun.endRouteChange();
                    }
                }
                return null;
            }, false).onFailure(e -> {
                LOG.warnf(e, "Route change by %s: %s -> DIRECT failed", caller, previous);
                cutoverRun.endRouteChange();
                if (!ctx.response().ended()) {
                    ctx.fail(e);
                }
            });
        });
    }

    private void finishDirectChoice(RoutingContext ctx, String caller, CaptureRoute previous, boolean gone) {
        cutoverRun.advanceRouteSwitch();
        CutoverRun.RouteSwitch phase = cutoverRun.routeSwitch();
        if (phase == CutoverRun.RouteSwitch.DIRECT) {
            LOG.infof("Route change by %s: %s -> DIRECT", caller, previous);
            if (!gone) {
                answerRoute(ctx, CaptureRoute.DIRECT);
            }
            return;
        }
        String reason = "the nodes did not report the route direct within " + cutoverRun.entryLimit().toSeconds() + " seconds: "
                + String.join("; ", cutoverRun.routeReportsUnmet(CaptureRoute.DIRECT));
        String nextStep = "check that both capture endpoints and their nodes are reachable and that each node reports, then request again";
        try {
            modes.setRoute(previous);
        } catch (StateStore.StateWriteException e) {
            LOG.errorf("Route change by %s: %s -> DIRECT cannot write the route %s back: %s; restore the writable state volume", caller, previous, previous, e.getMessage());
            if (!gone) {
                refuse(ctx, 503, StatusCode.STATE_FILE_NOT_WRITABLE, e.getMessage(), "make the state directory writable and request again");
            }
            return;
        }
        cutoverRun.advanceRouteSwitch();
        pushAndWait();
        if (gone) {
            LOG.warnf("Route change by %s abandoned: %s -> DIRECT: the caller closed the connection; the previous route stays", caller, previous);
            return;
        }
        LOG.warnf("Route change by %s refused: %s -> DIRECT: %s; the previous route stays", caller, previous, reason);
        refuse(ctx, 409, StatusCode.ROUTE_NOT_CONFIRMED, reason, nextStep);
    }

    record RouteResponse(CaptureRoute route, Map<ClusterName, StatusResponse.Capture> targets) {
    }

    private void clearTimeline(RoutingContext ctx) {
        synchronized (cutoverRun.stateChange()) {
            String caller = caller(ctx);
            Timeline before = modes.current().timeline();
            try {
                modes.clearTimeline(caller);
            } catch (StateStore.StateWriteException e) {
                LOG.errorf("Timeline clearing by %s refused: %s; the timeline stays; restore the writable state volume", caller, e.getMessage());
                refuse(ctx, 503, StatusCode.STATE_FILE_NOT_WRITABLE, e.getMessage(), "make the state directory writable and request again");
                return;
            }
            LOG.infof("Timeline cleared by %s: %d entries, %d dropped", caller, before.entries().size(), before.dropped());
            try {
                ctx.response().putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                        .end(mapper.writeValueAsString(modes.current().timeline()));
            } catch (JsonProcessingException e) {
                ctx.fail(e);
            }
        }
    }

    private void reloadRules(RoutingContext ctx) {
        String caller = caller(ctx);
        RulesFile.Reload reload;
        try {
            reload = operatorRules.reload();
        } catch (RulesFile.NotSetException e) {
            LOG.warnf("Rules reload by %s refused: %s", caller, e.getMessage());
            refuse(ctx, 409, StatusCode.RULES_FILE_NOT_SET, "the option switchyard.rules-file is not set, so the proxy has no rules file to read",
                    "set the option to the rules file and restart the proxy once, then reload after each edit of the file");
            return;
        } catch (RuntimeException e) {
            LOG.warnf("Rules reload by %s refused: %s; the previous rules stay", caller, e.getMessage());
            refuse(ctx, 400, StatusCode.RULES_INVALID, e.getMessage(), "fix the rules file and reload again; the rules in use stay until then");
            return;
        }
        writeGate.resetLogs();
        try {
            synchronized (cutoverRun.stateChange()) {
                modes.recordRules(reload.sha256(), caller);
            }
        } catch (StateStore.StateWriteException e) {
            LOG.errorf("Cannot record the rules file %s in the timeline: %s; restore the writable state volume", reload.file(), e.getMessage());
        }
        LOG.infof("Rules file %s reloaded by %s, SHA-256 %s: added %s, removed %s, changed %s", reload.file(), caller, reload.sha256(),
                quoted(reload.added()), quoted(reload.removed()), quoted(reload.changed()));
        ctx.response().putHeader(HttpHeaders.CONTENT_TYPE, "application/json").end(new JsonObject().put("sha256", reload.sha256())
                .put("added", new JsonArray(reload.added())).put("removed", new JsonArray(reload.removed()))
                .put("changed", new JsonArray(reload.changed())).encode());
    }

    private static String quoted(List<String> names) {
        return names.stream().map(name -> LogValues.quote(name, 200)).collect(Collectors.joining(",", "[", "]"));
    }

    private void purge(RoutingContext ctx) {
        synchronized (cutoverRun.stateChange()) {
            purgeTarget(ctx);
        }
    }

    private void purgeTarget(RoutingContext ctx) {
        String caller = caller(ctx);
        ClusterName target;
        try {
            target = ClusterName.valueOf(mapper.readTree(ctx.body().buffer().getBytes()).path("target").asText());
        } catch (IOException | RuntimeException e) {
            reject(ctx, "missing or unknown target");
            return;
        }
        Mode mode = modes.current().mode();
        Refusal refusal = new Refusal(ctx, "Purge", caller, "target " + target);
        if (mode == Mode.DRAINING_TO_GREEN || mode == Mode.DRAINING_TO_BLUE) {
            refusal.conflict(StatusCode.PURGE_WHILE_DRAINING, "the queue cannot be purged while the mode is " + mode, "wait until draining ends, then request again");
            return;
        }
        if (Routing.defaultCluster(mode) == target) {
            refusal.conflict(StatusCode.PURGE_ROUTED_TARGET, "the queue of " + target + " cannot be purged while the mode " + mode + " routes to it",
                    "switch to a mode that does not route to " + target + ", then request again");
            return;
        }
        if (readiness.isReady(target)) {
            refusal.conflict(StatusCode.PURGE_READY_TARGET, "cluster " + target + " is ready",
                    "stop cluster " + target + " and wait until it is no longer ready, then request again");
            return;
        }
        SwitchyardEventStore.Purged purged = store.purge(target);
        ingestion.rates().clear(target);
        LOG.infof("Purge by %s: target %s, %d batches dropped, seqId range %s", caller, target, purged.count(),
                purged.count() == 0 ? "none" : purged.fromSeqId() + " to " + purged.toSeqId());
        try {
            ctx.response().putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                    .end(mapper.writeValueAsString(new PurgeResponse(target, purged.count(), purged.fromSeqId(), purged.toSeqId())));
        } catch (JsonProcessingException e) {
            ctx.fail(e);
        }
    }

    record PurgeResponse(ClusterName target, long purged, Long fromSeqId, Long toSeqId) {
    }

    /** Answers 409 and logs the refusal with the caller and what it asked for, at WARN. */
    private record Refusal(RoutingContext ctx, String action, String caller, String change) {
        void conflict(StatusCode code, String reason, String next) {
            LOG.warnf("%s by %s refused: %s: %s", action, caller, change, reason);
            refuse(ctx, 409, code, reason, next);
        }
    }

    /** Answers a refusal with its code, the reason and the next step (R-STA-14, R-STA-15). */
    /** Answers a batch that failed admission with the target queue's current ID, from which the extension refreshes its expectation (R-ING-10). */
    private static void refuseAdmission(RoutingContext ctx, ClusterName source, Ingestion.AdmissionRefusedException refused) {
        StatusCode code;
        String reason;
        String next;
        switch (refused.reason()) {
            case EPOCH -> {
                code = StatusCode.EPOCH_MISMATCH;
                reason = "the batch from " + source + " does not belong to the controller's established recording epoch";
                next = "the extension sends it again once it records the controller's epoch";
            }
            case DEADLINE -> {
                code = StatusCode.ACCEPT_BY_PASSED;
                reason = "the batch from " + source + " has no valid Switchyard-Accept-By deadline or arrived after it";
                next = "the extension sends it again with a new deadline; check that the clocks of the nodes and the controller agree";
            }
            case QUEUE_ID -> {
                code = StatusCode.QUEUE_CHANGED;
                reason = "the batch from " + source + " expected another queue of " + source.peer() + " than the current one";
                next = "the extension sends it again to the current queue";
            }
            default -> throw new IllegalStateException("not an admission refusal: " + refused.reason());
        }
        ctx.response().setStatusCode(409).putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                .end(new JsonObject().put("code", code.name()).put("reason", reason).put("next", next).put("queueId", refused.queueId()).encode());
    }

    private static void refuse(RoutingContext ctx, int status, StatusCode code, String reason, String next) {
        if (code.kind() == StatusCode.Kind.ADVICE || code.kind() == StatusCode.Kind.CHECK) {
            throw new IllegalArgumentException(code + " is not a refusal code");
        }
        ctx.response().setStatusCode(status).putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                .end(new JsonObject().put("code", code.name()).put("reason", reason).put("next", next).encode());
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
        if (batch.sourceVersion() == null || batch.sourceVersion().isBlank()) {
            return "missing sourceVersion";
        }
        if (batch.keyId() == null || batch.keyId().isBlank()) {
            return "missing keyId";
        }
        if (batch.realm() == null || batch.realm().isBlank()) {
            return "missing realm";
        }
        if (batch.userIds() != null && batch.userIds().contains(null)) {
            return "null in userIds";
        }
        if (batch.sessionIds() != null && batch.sessionIds().contains(null)) {
            return "null in sessionIds";
        }
        if (batch.singleUseKeys() != null && batch.singleUseKeys().contains(null)) {
            return "null in singleUseKeys";
        }
        if (batch.items() == null || batch.items().contains(null)) {
            return "missing items";
        }
        if (batch.items().stream().anyMatch(i -> i.type() == null || i.type().isBlank())) {
            return "missing item type";
        }
        return null;
    }

    private static void reject(RoutingContext ctx, String reason) {
        LOG.debugf("Rejected ingestion request: %s", reason);
        ctx.response().setStatusCode(400).putHeader(HttpHeaders.CONTENT_TYPE, "text/plain").end(reason);
    }
}
