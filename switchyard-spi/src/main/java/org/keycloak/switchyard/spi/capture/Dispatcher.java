// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.trace.Span;
import org.jboss.logging.Logger;
import org.keycloak.common.Version;
import org.keycloak.common.util.Time;
import org.keycloak.switchyard.common.ApplyAnswer;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CrossingChange;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.IngestResponse;
import org.keycloak.switchyard.common.MissingReference;
import org.keycloak.switchyard.common.Release;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.WireCodes;
import org.keycloak.switchyard.common.WireHeaders;
import org.keycloak.switchyard.spi.ItemCipher;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.SwitchyardConfig;
import org.keycloak.switchyard.spi.SwitchyardMetrics;

/**
 * Sends serialized batches to the route's destination and counts failures; one instance per node (R-SPI-10, R-SPI-12).
 */
public final class Dispatcher {

    private static final String NO_ANSWER = "no answer within ";
    private static final String QUEUE_FULL = "QUEUE_FULL";

    private static final Logger LOG = Logger.getLogger(Dispatcher.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    static final Duration DIRECT_APPLY_FENCE_MARGIN = Duration.ofSeconds(5);
    private static final String APPLY_PATH = "/switchyard/apply";
    private static final String RELEASES_PATH = "/switchyard/releases";
    static final String PROXY_RELEASES_PATH = "/q/switchyard/releases";

    private final SwitchyardConfig config;
    private final Guard guard;
    private final CaptureSwitch capture;
    private final HttpClient http;
    private final ItemCipher cipher;
    private final UUID incarnation = UUID.randomUUID();
    private final ObligationCounter obligations = new ObligationCounter(incarnation);
    private long reportSequence;
    private volatile SwitchyardMetrics metrics = SwitchyardMetrics.NONE;
    private volatile GroupDispatch.QueueView queue = () -> null;
    private volatile boolean proxyReachable = true;
    private final AtomicLong outages = new AtomicLong();
    // R-SPI-81: since when the controller has answered without a break, or -1 while it does not
    private volatile long proxyReadySince = -1;
    private final PeerReadiness peer;
    private final ControllerReadiness controller;

    public Dispatcher(SwitchyardConfig config) {
        this(config, new Guard());
    }

    public Dispatcher(SwitchyardConfig config, Guard guard) {
        this.config = config;
        this.guard = guard;
        this.capture = new CaptureSwitch(config, Time::currentTimeMillis);
        this.cipher = new ItemCipher(config.encryptionKey());
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(config.dispatchTimeout()).build();
        this.peer = new PeerReadiness(config, capture::view);
        this.controller = new ControllerReadiness(config);
    }

    /** Whether this node may send to the other cluster on the direct route (R-SPI-126). */
    public PeerReadiness peer() {
        return peer;
    }

    /** Whether this node may send to the controller on the proxy route (R-SPI-128). */
    public ControllerReadiness controller() {
        return controller;
    }

    /** Whether a batch may go by the route now; asks for a check of a closed gate on the proxy route (R-SPI-126, R-SPI-128). */
    public boolean sending(CaptureRoute route) {
        if (route == CaptureRoute.DIRECT) {
            return peer.ready();
        }
        if (controller.accepting()) {
            return true;
        }
        controller.demand();
        return false;
    }

    /** Whether a release may go by the route now; on the proxy route only while the other cluster is ready, whether or not the queue accepts. */
    public boolean releasing(CaptureRoute route) {
        if (route == CaptureRoute.DIRECT) {
            return peer.ready();
        }
        if (controller.peerReady()) {
            return true;
        }
        controller.demand();
        return false;
    }

    public SwitchyardConfig config() {
        return config;
    }

    public ItemCipher cipher() {
        return cipher;
    }

    Guard guard() {
        return guard;
    }

    /** The obligations this process committed and saw confirmed (R-STA-45). */
    public ObligationCounter obligations() {
        return obligations;
    }

    public CaptureSwitch capture() {
        return capture;
    }

    public SwitchyardMetrics metrics() {
        return metrics;
    }

    /** This node process's identity, which orders its reports and matches its departure (R-CAP-15, R-CAP-20). */
    UUID incarnation() {
        return incarnation;
    }

    /** The next sequence of this process's reports (R-CAP-15). */
    synchronized long nextReportSequence() {
        return ++reportSequence;
    }

    /** The controller's queue as the node reports name it, which a resync on the proxy route expects (R-SPI-115); set once in {@code postInit}. */
    public void queue(GroupDispatch.QueueView queue) {
        this.queue = queue;
    }

    String expectedQueue() {
        return queue.current();
    }

    /** Set once in the listener factory's {@code postInit}, when Keycloak's registry is in place (D-215). */
    public void metrics(SwitchyardMetrics metrics) {
        this.metrics = metrics;
        guard.metrics(metrics);
        obligations.metrics(metrics);
    }

    /** Whether the node captures and sends (R-CAP-3, D-75). */
    public boolean recording() {
        return capture.recording();
    }

    /**
     * Sends a batch of the common dispatch path and waits at most {@code timeoutMillis} for the whole exchange, as the guard holds its locks
     * meanwhile; never throws. The deadline goes into {@code Switchyard-Apply-By} on the direct route and into {@code Switchyard-Accept-By} on
     * the proxy route, whose answer names the outcome and the accepting queue (R-SPI-89, R-SPI-111). A proxy send carries the queue its ordering
     * was checked against in {@code Switchyard-Queue-Id}, and a refusal names the current one (R-SPI-115).
     */
    public GroupDispatch.Answer attempt(GroupDispatch.Origin origin, CaptureRoute route, SwitchyardBatch batch, long deadline, long timeoutMillis, String expectedQueue) {
        SwitchyardMetrics metrics = this.metrics;
        boolean direct = route == CaptureRoute.DIRECT;
        if (direct && !peer.ready()) {
            // R-SPI-126: nothing goes to the other cluster until a check of it succeeds
            LOG.debugf("Batch %s waits: cluster %s is not ready", batch.batchId(), config.cluster().peer());
            return GroupDispatch.Answer.unsent("the other cluster is not ready");
        }
        if (!direct && !sending(route)) {
            // R-SPI-128: nothing goes to the controller until a check finds its queue accepting
            LOG.debugf("Batch %s waits: the controller's queue does not accept batches", batch.batchId());
            return GroupDispatch.Answer.unsent("the controller's queue does not accept batches");
        }
        // R-TRC-4: the live dispatch's span or the relay's is current
        Span span = Span.current();
        Tracing.describe(span, batch.batchId(), batch.realm(), batch.sourceCluster(), config.cluster().peer(), batch.sourceVersion(), batch.items(),
                !Boolean.TRUE.equals(batch.unguarded()));
        long start = System.nanoTime();
        GroupDispatch.Answer answer = send(direct, batch, deadline, timeoutMillis, expectedQueue);
        metrics.send(System.nanoTime() - start);
        String outcome = answer.status() / 100 == 2 ? "sent" : answer.status() > 0 ? "rejected" : "failed";
        Tracing.outcome(span, outcome);
        if (!"sent".equals(outcome)) {
            // R-MET-6, R-LOG-13: one counter with the outcome, and a line that names the batch but none of its contents
            metrics.sendFailed("rejected".equals(outcome) ? SwitchyardMetrics.Failure.REJECTED
                    : answer.reason() != null && answer.reason().startsWith(NO_ANSWER) ? SwitchyardMetrics.Failure.TIMEOUT : SwitchyardMetrics.Failure.FAILED);
            LOG.debugf("Dispatch of batch %s to %s failed: %s", batch.batchId(), destinationName(direct), answer.reason());
        }
        return answer;
    }

    private GroupDispatch.Answer send(boolean direct, SwitchyardBatch batch, long deadline, long timeoutMillis, String expectedQueue) {
        URI destination = destination(batch.realm(), direct);
        if (destination == null) {
            return GroupDispatch.Answer.unsent("the other cluster's peer-url is not configured");
        }
        byte[] body;
        try {
            body = MAPPER.writeValueAsBytes(batch);
        } catch (IOException e) {
            return GroupDispatch.Answer.unsent("the batch cannot be serialized: " + e.getMessage());
        }
        metrics.batchBytes(body.length);
        Duration timeout = Duration.ofMillis(Math.max(1, timeoutMillis));
        HttpRequest request = request(destination, body, timeout, direct ? WireHeaders.APPLY_BY : WireHeaders.ACCEPT_BY, deadline,
                direct ? null : expectedQueue);
        CompletableFuture<HttpResponse<String>> exchange = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            HttpResponse<String> response = exchange.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            String refusal = response.body() == null || response.body().isBlank() ? "" : ": " + abbreviate(response.body());
            if (response.headers().firstValue(WireHeaders.SWITCHYARD_VERSION).isEmpty()) {
                // D-387: another server's answer, such as a load balancer's 502, leaves the outcome unknown
                reached(direct, false);
                return GroupDispatch.Answer.none(destinationName(direct) + " responded " + response.statusCode() + " without Switchyard's answer" + refusal);
            }
            reached(direct, true);
            if (response.statusCode() / 100 != 2) {
                String code = code(response.body(), direct ? "error" : "code");
                if (code == null || !(direct ? WireCodes.APPLY : WireCodes.INGEST).contains(code)) {
                    // D-387: only a code the source knows makes the failure certain
                    return GroupDispatch.Answer.none(destinationName(direct) + " responded " + response.statusCode() + " without a known code" + refusal);
                }
                if (!direct && QUEUE_FULL.equals(code)) {
                    // R-SPI-128, R-SPI-81: the gate closes and the retry time restarts until a check finds room
                    controller.refused();
                }
                List<CrossingChange> crossing = List.of();
                MissingReference missing = null;
                try {
                    if (direct && CrossingChange.Refusal.ERROR.equals(code)) {
                        crossing = MAPPER.readValue(response.body(), CrossingChange.Refusal.class).changes();
                    } else if (direct && MissingReference.Refusal.ERROR.equals(code)) {
                        // R-SPI-127: the kind and name tell the operator what to create
                        MissingReference named = MAPPER.readValue(response.body(), MissingReference.Refusal.class).missing();
                        // without the kind and name it stays a certain failure like any other
                        missing = named.kind() == null || named.name() == null ? null : named;
                    }
                } catch (IOException e) {
                    return GroupDispatch.Answer.none("the other cluster's refusal cannot be read: " + e.getMessage());
                }
                return new GroupDispatch.Answer(response.statusCode(), null, direct ? null : currentQueue(response.body()),
                        destinationName(direct) + " responded " + response.statusCode() + refusal, true, crossing, null, missing);
            }
            if (direct) {
                ApplyAnswer applied;
                try {
                    // R-APL-43: the lists of the applied items, which the confirmation stores; an empty body lists nothing
                    applied = response.body() == null || response.body().isBlank() ? null : MAPPER.readValue(response.body(), ApplyAnswer.class);
                } catch (IOException e) {
                    return GroupDispatch.Answer.none("the other cluster's answer cannot be read: " + e.getMessage());
                }
                return new GroupDispatch.Answer(response.statusCode(), DeliveryOutcome.APPLIED, null, null, true, null,
                        applied == null ? null : applied.items());
            }
            IngestResponse ingested;
            try {
                ingested = MAPPER.readValue(response.body(), IngestResponse.class);
            } catch (IOException e) {
                return GroupDispatch.Answer.none("the proxy's answer cannot be read: " + e.getMessage());
            }
            if (ingested.outcome() == null) {
                return GroupDispatch.Answer.none("the proxy's answer names no outcome");
            }
            return new GroupDispatch.Answer(response.statusCode(), ingested.outcome(), ingested.queueId(),
                    ingested.outcome() == DeliveryOutcome.FAILED ? "the proxy could not deliver the batch" : null, true, null, null);
        } catch (TimeoutException e) {
            exchange.cancel(true);
            reached(direct, false);
            return GroupDispatch.Answer.none(NO_ANSWER + timeout);
        } catch (ExecutionException e) {
            reached(direct, false);
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (timedOut(cause)) {
                return GroupDispatch.Answer.none(NO_ANSWER + timeout);
            }
            return GroupDispatch.Answer.none(cause.getClass().getSimpleName() + (cause.getMessage() == null ? "" : ": " + cause.getMessage()));
        } catch (InterruptedException e) {
            exchange.cancel(true);
            Thread.currentThread().interrupt();
            reached(direct, false);
            return GroupDispatch.Answer.none("interrupted");
        }
    }

    /**
     * Sends a release of retired obligations by the route of the batches, to the other cluster or through the controller, and waits at most
     * {@code timeoutMillis}; returns null once the other cluster's extension acknowledged it, or why it did not, and never throws (R-SPI-125,
     * D-391). On the direct route nothing goes while the other cluster is not ready (R-SPI-126).
     */
    public String release(CaptureRoute route, Release release, long timeoutMillis) {
        boolean direct = route == CaptureRoute.DIRECT;
        if (!releasing(route)) {
            return "the other cluster is not ready";
        }
        URI destination = direct ? destination(release.realm(), RELEASES_PATH) : URI.create(config.controllerUrl().toString().replaceAll("/+$", "")
                + PROXY_RELEASES_PATH);
        if (destination == null) {
            return "the other cluster's peer-url is not configured";
        }
        byte[] body;
        try {
            body = MAPPER.writeValueAsBytes(release);
        } catch (IOException e) {
            return "the release cannot be serialized: " + e.getMessage();
        }
        Duration timeout = Duration.ofMillis(Math.max(1, timeoutMillis));
        CompletableFuture<HttpResponse<String>> exchange = http.sendAsync(request(destination, body, timeout, null, null, null),
                HttpResponse.BodyHandlers.ofString());
        try {
            HttpResponse<String> response = exchange.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            boolean switchyard = response.headers().firstValue(WireHeaders.SWITCHYARD_VERSION).isPresent();
            reached(direct, switchyard);
            if (switchyard && response.statusCode() / 100 == 2) {
                return null;
            }
            String refusal = response.body() == null || response.body().isBlank() ? "" : ": " + abbreviate(response.body());
            return destinationName(direct) + " responded " + response.statusCode() + (switchyard ? "" : " without Switchyard's answer") + refusal;
        } catch (TimeoutException e) {
            exchange.cancel(true);
            reached(direct, false);
            return NO_ANSWER + timeout;
        } catch (ExecutionException e) {
            reached(direct, false);
            Throwable cause = e.getCause() == null ? e : e.getCause();
            return timedOut(cause) ? NO_ANSWER + timeout
                    : cause.getClass().getSimpleName() + (cause.getMessage() == null ? "" : ": " + cause.getMessage());
        } catch (InterruptedException e) {
            exchange.cancel(true);
            Thread.currentThread().interrupt();
            return "interrupted";
        }
    }

    /** Whether the proxy answered the last call of this node, a send, a relayed batch or a node report (R-SPI-80). */
    boolean proxyReachable() {
        return proxyReachable;
    }

    /** How often a call of this node found the proxy unreachable, so a later answer does not hide an outage (R-SPI-81). */
    long outages() {
        return outages.get();
    }

    synchronized void reached(boolean reachable) {
        if (reachable != proxyReachable) {
            if (reachable) {
                LOG.infof("The controller answers the extension on %s again", config.cluster());
            } else {
                LOG.warnf("The controller does not answer the extension on %s; node reports will retry, and recorded changes wait for it", config.cluster());
            }
        }
        if (!reachable) {
            outages.incrementAndGet();
            proxyReadySince = -1;
        } else if (proxyReadySince < 0) {
            proxyReadySince = Time.currentTimeMillis();
        }
        proxyReachable = reachable;
    }

    /** Since when the route's destination has been ready without a break, or now if it is not (R-SPI-81, R-SPI-126, R-SPI-128). */
    public long readySince(CaptureRoute route) {
        long since;
        if (route == CaptureRoute.DIRECT) {
            since = peer.readySince();
        } else {
            long reachable = proxyReadySince;
            long accepting = controller.readySince();
            since = reachable < 0 || accepting < 0 ? -1 : Math.max(reachable, accepting);
        }
        return since < 0 ? Time.currentTimeMillis() : since;
    }

    private void reached(boolean direct, boolean reachable) {
        if (!direct) {
            reached(reachable);
            if (!reachable) {
                // R-SPI-128: a send without an answer closes the gate as a full queue does
                controller.refused();
            }
        } else if (!reachable) {
            peer.unanswered();
        }
    }

    /** Stops the checks of the other cluster and of the controller. */
    public void close() {
        peer.close();
        controller.close();
    }

    // R-TRC-1: the context of the current span, which is the dispatch span
    private HttpRequest request(URI destination, byte[] body, Duration timeout, String deadlineHeader, Long deadline, String expectedQueue) {
        HttpRequest.Builder request = HttpRequest.newBuilder(destination)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + config.secret())
                .header(WireHeaders.KEYCLOAK_VERSION, Version.VERSION)
                .header(WireHeaders.SWITCHYARD_VERSION, Switchyard.VERSION)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (deadline != null) {
            request.header(deadlineHeader, deadline.toString());
        }
        if (expectedQueue != null) {
            request.header(WireHeaders.QUEUE_ID, expectedQueue);
        }
        Tracing.inject(request);
        return request.build();
    }

    /** The queue that a refusal of the controller names as current, as a hint to refresh, or {@code null} (R-SPI-115). */
    private static String code(String body, String field) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            JsonNode code = MAPPER.readTree(body).get(field);
            return code == null || !code.isTextual() ? null : code.asText();
        } catch (IOException e) {
            return null;
        }
    }

    private static String currentQueue(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readValue(body, IngestResponse.class).queueId();
        } catch (IOException e) {
            return null;
        }
    }

    private URI destination(String realm, boolean direct) {
        return direct ? destination(realm, APPLY_PATH) : config.eventsUrl();
    }

    private URI destination(String realm, String path) {
        if (config.peerUrl() == null) {
            return null;
        }
        String encodedRealm = URLEncoder.encode(realm, StandardCharsets.UTF_8).replace("+", "%20");
        return URI.create(config.peerUrl().toString().replaceAll("/+$", "") + "/realms/" + encodedRealm + path);
    }

    private static boolean timedOut(Throwable cause) {
        Throwable current = cause;
        while (current instanceof CompletionException && current.getCause() != null) {
            current = current.getCause();
        }
        return current instanceof HttpTimeoutException;
    }

    private static String destinationName(boolean direct) {
        return direct ? "the other cluster" : "the proxy";
    }

    private static String abbreviate(String text) {
        return text.length() <= 500 ? text : text.substring(0, 500) + "...";
    }
}
