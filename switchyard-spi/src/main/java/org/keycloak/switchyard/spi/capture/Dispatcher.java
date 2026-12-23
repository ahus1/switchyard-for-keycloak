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
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.trace.Span;
import org.jboss.logging.Logger;
import org.keycloak.common.Version;
import org.keycloak.common.util.Time;
import org.keycloak.switchyard.common.BatchSummary;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CloneEvidence;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.DirectSendCounts;
import org.keycloak.switchyard.common.DirectSendCounts.Count;
import org.keycloak.switchyard.common.DirectSendCounts.Origin;
import org.keycloak.switchyard.common.DirectSendCounts.Outcome;
import org.keycloak.switchyard.common.IngestResponse;
import org.keycloak.switchyard.common.SwitchyardBatch;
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

    private static final Logger LOG = Logger.getLogger(Dispatcher.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    static final Duration DIRECT_APPLY_FENCE_MARGIN = Duration.ofSeconds(5);
    private static final String APPLY_PATH = "/switchyard/apply";

    private final SwitchyardConfig config;
    private final Guard guard;
    private final CaptureSwitch capture;
    private final HttpClient http;
    private final ItemCipher cipher;
    private final AtomicLong withoutRows = new AtomicLong();
    private final UUID incarnation = UUID.randomUUID();
    private final ObligationCounter obligations = new ObligationCounter(incarnation);
    private final AtomicLongArray directAttempts = new AtomicLongArray(Origin.values().length * Outcome.values().length);
    private long reportSequence;
    private volatile SwitchyardMetrics metrics = SwitchyardMetrics.NONE;
    private volatile GroupDispatch.QueueView queue = () -> null;
    private volatile boolean proxyReachable = true;
    private final AtomicLong outages = new AtomicLong();
    private volatile boolean peerReachable;
    // R-SPI-81: since when each destination has answered without a break, or -1 while it does not
    private volatile long proxyReadySince = -1;
    private volatile long peerReadySince = -1;
    private volatile boolean peerEligible = true;
    private final AtomicLong peerOutages = new AtomicLong();

    public Dispatcher(SwitchyardConfig config) {
        this(config, new Guard());
    }

    public Dispatcher(SwitchyardConfig config, Guard guard) {
        this.config = config;
        this.guard = guard;
        this.capture = new CaptureSwitch(config, Time::currentTimeMillis);
        this.cipher = new ItemCipher(config.encryptionKey());
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(config.dispatchTimeout()).build();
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

    synchronized DirectSendCounts directSends() {
        var counts = new ArrayList<Count>();
        for (Origin origin : Origin.values()) {
            for (Outcome outcome : Outcome.values()) {
                counts.add(new Count(origin, outcome, directAttempts.get(index(origin, outcome))));
            }
        }
        return new DirectSendCounts(incarnation, ++reportSequence, counts);
    }

    private static int index(Origin origin, Outcome outcome) {
        return origin.ordinal() * Outcome.values().length + outcome.ordinal();
    }

    private void directAttempt(boolean direct, Origin origin, Outcome outcome) {
        if (direct) {
            directAttempts.incrementAndGet(index(origin, outcome));
            metrics.directSend(origin, outcome);
        }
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
        // R-TRC-4: the live dispatch's span or the relay's is current
        Span span = Span.current();
        Tracing.describe(span, batch.batchId(), batch.realm(), batch.sourceCluster(), config.cluster().peer(), batch.sourceVersion(), batch.items(),
                !Boolean.TRUE.equals(batch.unguarded()));
        long start = System.nanoTime();
        GroupDispatch.Answer answer = send(origin, direct, batch, deadline, timeoutMillis, expectedQueue);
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

    private GroupDispatch.Answer send(GroupDispatch.Origin origin, boolean direct, SwitchyardBatch batch, long deadline, long timeoutMillis,
            String expectedQueue) {
        Origin counted = origin == GroupDispatch.Origin.LIVE ? Origin.LIVE : Origin.OUTBOX_RELAY;
        URI destination = destination(batch.realm(), direct);
        if (destination == null) {
            directAttempt(direct, counted, Outcome.FAILURE);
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
            reached(direct, true);
            directAttempt(direct, counted, response.statusCode() / 100 == 2 ? Outcome.ACKNOWLEDGED : Outcome.REJECTED);
            if (response.statusCode() / 100 != 2) {
                String refusal = response.body() == null || response.body().isBlank() ? "" : ": " + abbreviate(response.body());
                return new GroupDispatch.Answer(response.statusCode(), null, direct ? null : currentQueue(response.body()),
                        destinationName(direct) + " responded " + response.statusCode() + refusal, true);
            }
            if (direct) {
                return new GroupDispatch.Answer(response.statusCode(), DeliveryOutcome.APPLIED, null, null, true);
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
                    ingested.outcome() == DeliveryOutcome.FAILED ? "the proxy could not deliver the batch" : null, true);
        } catch (TimeoutException e) {
            directAttempt(direct, counted, Outcome.TIMEOUT);
            exchange.cancel(true);
            reached(direct, false);
            return GroupDispatch.Answer.none(NO_ANSWER + timeout);
        } catch (ExecutionException e) {
            reached(direct, false);
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (timedOut(cause)) {
                directAttempt(direct, counted, Outcome.TIMEOUT);
                return GroupDispatch.Answer.none(NO_ANSWER + timeout);
            }
            directAttempt(direct, counted, Outcome.FAILURE);
            return GroupDispatch.Answer.none(cause.getClass().getSimpleName() + (cause.getMessage() == null ? "" : ": " + cause.getMessage()));
        } catch (InterruptedException e) {
            directAttempt(direct, counted, Outcome.FAILURE);
            exchange.cancel(true);
            Thread.currentThread().interrupt();
            reached(direct, false);
            return GroupDispatch.Answer.none("interrupted");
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

    /** Whether the other cluster's capture report answered the last probe (R-SPI-90, R-SPI-92). */
    boolean peerReachable() {
        return peerReachable;
    }

    /** How often the other cluster's capture report did not answer. */
    long peerOutages() {
        return peerOutages.get();
    }

    synchronized void peerReached(boolean reachable) {
        if (reachable != peerReachable) {
            if (reachable) {
                LOG.infof("Cluster %s answers the extension on %s", config.cluster().peer(), config.cluster());
            } else {
                LOG.warnf("Cluster %s does not answer the extension on %s; readiness checks will retry, and recorded changes wait for it", config.cluster().peer(), config.cluster());
            }
        }
        if (!reachable) {
            peerOutages.incrementAndGet();
            peerReadySince = -1;
        } else if (peerReadySince < 0) {
            peerReadySince = Time.currentTimeMillis();
        }
        peerReachable = reachable;
    }

    /**
     * Records whether the other cluster's stored decision lets the clusters replicate directly: the same recording epoch and clone-ready marker as
     * this cluster's (R-CAP-27). The other cluster counts as ready on the direct route only while it does, so the time before it proved the clone is
     * not charged to a dispatch's retry time; what {@link #peerReachable()} reports does not change.
     */
    synchronized void peerProbed(boolean reachable, CaptureRecord peer) {
        boolean eligible = CloneEvidence.peerEligible(capture.view(), peer);
        if (eligible != peerEligible) {
            peerReadySince = -1;
        }
        peerEligible = eligible;
        peerReached(reachable);
    }

    /** Since when the route's destination has answered without a break, or now if it does not (R-SPI-81). */
    public long readySince(CaptureRoute route) {
        long since = route == CaptureRoute.DIRECT ? (peerEligible ? peerReadySince : -1) : proxyReadySince;
        return since < 0 ? Time.currentTimeMillis() : since;
    }

    private void reached(boolean direct, boolean reachable) {
        if (direct) {
            peerReached(reachable);
        } else {
            reached(reachable);
        }
    }

    /**
     * Sends a resync batch to the route's destination and returns its response; unlike {@link #attempt}, a failure reaches the caller (R-RSY-2).
     * It waits the dispatch timeout, as a live dispatch does, so the guard's locks last no longer (R-RSY-10, D-269). It holds the direct gate
     * until the send ends, as a resync has no durable fence: the node leaves the direct route only after a direct resync finished (T-430).
     */
    HttpResponse<String> resync(String realm, byte[] body, String expectedQueue) throws IOException, InterruptedException {
        try (GroupDispatch.Held held = capture.initiating()) {
            return resyncHeld(realm, body, expectedQueue);
        }
    }

    private HttpResponse<String> resyncHeld(String realm, byte[] body, String expectedQueue) throws IOException, InterruptedException {
        boolean direct = capture.route() == CaptureRoute.DIRECT;
        // R-SPI-111: the controller accepts by the same window that the other cluster applies by
        long applyBy = Time.currentTimeMillis() + config.directApplyWindow().toMillis();
        URI destination = destination(realm, direct);
        if (destination == null) {
            directAttempt(direct, Origin.RESYNC, Outcome.FAILURE);
            peerReached(false);
            throw new IOException("the other cluster's peer-url is not configured");
        }
        try {
            HttpResponse<String> response = http.send(request(destination, body, config.dispatchTimeout(), direct ? WireHeaders.APPLY_BY : WireHeaders.ACCEPT_BY,
                    applyBy, direct ? null : expectedQueue), HttpResponse.BodyHandlers.ofString());
            directAttempt(direct, Origin.RESYNC, response.statusCode() / 100 == 2 ? Outcome.ACKNOWLEDGED : Outcome.REJECTED);
            return response;
        } catch (IOException e) {
            directAttempt(direct, Origin.RESYNC, e instanceof HttpTimeoutException ? Outcome.TIMEOUT : Outcome.FAILURE);
            if (direct) {
                peerReached(false);
            }
            throw e;
        } catch (InterruptedException e) {
            directAttempt(direct, Origin.RESYNC, Outcome.FAILURE);
            if (direct) {
                peerReached(false);
            }
            throw e;
        }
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
        if (!direct) {
            return config.eventsUrl();
        }
        if (config.peerUrl() == null) {
            return null;
        }
        String encodedRealm = URLEncoder.encode(realm, StandardCharsets.UTF_8).replace("+", "%20");
        return URI.create(config.peerUrl().toString().replaceAll("/+$", "") + "/realms/" + encodedRealm + APPLY_PATH);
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

    // R-SPI-29
    void sentWithoutRows(BatchSummary summary) {
        long count = withoutRows.incrementAndGet();
        LOG.debugf("No stored rows to lock for %s, sending it unguarded; batches without rows: %d", summary, count);
    }

    public long sentWithoutRows() {
        return withoutRows.get();
    }
}
