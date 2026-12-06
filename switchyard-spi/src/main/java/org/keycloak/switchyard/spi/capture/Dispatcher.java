// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jboss.logging.Logger;
import org.keycloak.common.Version;
import org.keycloak.common.util.Time;
import org.keycloak.switchyard.common.BatchSummary;
import org.keycloak.switchyard.common.WireHeaders;
import org.keycloak.switchyard.spi.ItemCipher;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.SwitchyardConfig;
import org.keycloak.switchyard.spi.SwitchyardMetrics;
import org.keycloak.switchyard.spi.outbox.Outbox;
import org.keycloak.switchyard.spi.outbox.Outboxes;

/**
 * Sends serialized batches to the proxy and counts failures; one instance per node (R-SPI-10, R-SPI-12).
 */
public final class Dispatcher {

    private static final Logger LOG = Logger.getLogger(Dispatcher.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final SwitchyardConfig config;
    private final Guard guard;
    private final CaptureSwitch capture;
    private final Outbox outbox;
    private final HttpClient http;
    private final ItemCipher cipher;
    private final AtomicLong dispatchFailures = new AtomicLong();
    private final AtomicLong captureFailures = new AtomicLong();
    private final AtomicLong guardTimeouts = new AtomicLong();
    private final AtomicLong withoutRows = new AtomicLong();
    private final AtomicLong outboxFailures = new AtomicLong();
    private volatile SwitchyardMetrics metrics = SwitchyardMetrics.NONE;
    private volatile boolean proxyReachable = true;
    private final AtomicLong outages = new AtomicLong();

    public Dispatcher(SwitchyardConfig config) {
        this(config, new Guard());
    }

    Dispatcher(SwitchyardConfig config, Guard guard) {
        this(config, guard, Outboxes.of(config.cluster()));
    }

    public Dispatcher(SwitchyardConfig config, Guard guard, Outbox outbox) {
        this.config = config;
        this.guard = guard;
        this.outbox = outbox;
        this.capture = new CaptureSwitch(config, Time::currentTimeMillis, outbox);
        this.cipher = new ItemCipher(config.encryptionKey());
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(config.dispatchTimeout()).build();
    }

    SwitchyardConfig config() {
        return config;
    }

    public ItemCipher cipher() {
        return cipher;
    }

    Guard guard() {
        return guard;
    }

    public CaptureSwitch capture() {
        return capture;
    }

    /** The cluster's outbox, or {@link org.keycloak.switchyard.spi.outbox.NoOutbox} on Keycloak 26.6 (R-SPI-84). */
    public Outbox outbox() {
        return outbox;
    }

    public SwitchyardMetrics metrics() {
        return metrics;
    }

    /** Set once in the listener factory's {@code postInit}, when Keycloak's registry is in place (D-215). */
    public void metrics(SwitchyardMetrics metrics) {
        this.metrics = metrics;
        guard.metrics(metrics);
    }

    /** Whether the node captures and sends (R-CAP-3, D-75). */
    public boolean recording() {
        return capture.recording();
    }

    /**
     * Whether the capture entry points record their targets: while recording, or while asleep with metrics on, to count what
     * recording would send; otherwise they return at once (R-MET-3, D-216).
     */
    public boolean capturing() {
        return capture.recording() || metrics.enabled();
    }

    /** The outcome of a send for the dispatch span, and the reason of a failure. */
    record Sent(String outcome, String reason) {

        boolean failed() {
            return !"sent".equals(outcome);
        }
    }

    /**
     * Sends the batch and waits at most the dispatch timeout; never throws, so the end-user request completes (C-5).
     * Returns the outcome for the dispatch span: {@code sent}, {@code rejected} or {@code failed} (R-TRC-4).
     */
    String send(BatchSummary summary, byte[] body) {
        return send(summary, body, false).outcome();
    }

    /**
     * Sends the batch as {@link #send(BatchSummary, byte[])} does; with {@code outboxed}, a failure is logged without the resync body, as
     * the caller writes the batch to the outbox (R-SPI-72, R-SPI-84).
     */
    Sent send(BatchSummary summary, byte[] body, boolean outboxed) {
        SwitchyardMetrics metrics = this.metrics;
        metrics.batchBytes(body.length);
        long start = System.nanoTime();
        try {
            HttpResponse<String> response = http.send(request(body, config.dispatchTimeout()), HttpResponse.BodyHandlers.ofString());
            metrics.send(System.nanoTime() - start);
            reached(true);
            if (response.statusCode() / 100 == 2) {
                LOG.debugf("Dispatched %s", summary);
                return new Sent("sent", null);
            }
            // R-STA-10: the proxy's refusal names the reason, such as both Switchyard versions
            String refusal = response.body() == null || response.body().isBlank() ? "" : ": " + abbreviate(response.body());
            String reason = "the proxy responded " + response.statusCode() + refusal;
            dispatchFailed(summary, reason, SwitchyardMetrics.Failure.REJECTED, outboxed);
            return new Sent("rejected", reason);
        } catch (IOException e) {
            metrics.send(System.nanoTime() - start);
            reached(false);
            // the span keeps "failed" for a timeout (R-TRC-4); the counter tells them apart (R-MET-6)
            String reason = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
            dispatchFailed(summary, reason, e instanceof HttpTimeoutException ? SwitchyardMetrics.Failure.TIMEOUT : SwitchyardMetrics.Failure.FAILED,
                    outboxed);
            return new Sent("failed", reason);
        } catch (InterruptedException e) {
            metrics.send(System.nanoTime() - start);
            Thread.currentThread().interrupt();
            dispatchFailed(summary, "interrupted", SwitchyardMetrics.Failure.FAILED, outboxed);
            return new Sent("failed", "interrupted");
        }
    }

    /** The proxy's answer to a relayed batch: its status, or {@code -1} without an answer, and the reason of a failure. */
    record Relayed(int status, String reason) {

        boolean acknowledged() {
            return status / 100 == 2;
        }
    }

    /**
     * Sends a batch of the outbox relay and waits at most {@code timeout} for the whole exchange, body included, as the relay holds its locks
     * meanwhile; never throws (R-SPI-77, R-SPI-80).
     */
    Relayed relay(byte[] body, Duration timeout) {
        metrics.batchBytes(body.length);
        CompletableFuture<HttpResponse<String>> exchange = http.sendAsync(request(body, timeout), HttpResponse.BodyHandlers.ofString());
        try {
            HttpResponse<String> response = exchange.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            reached(true);
            String refusal = response.body() == null || response.body().isBlank() ? "" : ": " + abbreviate(response.body());
            return new Relayed(response.statusCode(), "the proxy responded " + response.statusCode() + refusal);
        } catch (TimeoutException e) {
            exchange.cancel(true);
            reached(false);
            return new Relayed(-1, "no answer within " + timeout);
        } catch (ExecutionException e) {
            reached(false);
            Throwable cause = e.getCause() == null ? e : e.getCause();
            return new Relayed(-1, cause.getClass().getSimpleName() + (cause.getMessage() == null ? "" : ": " + cause.getMessage()));
        } catch (InterruptedException e) {
            exchange.cancel(true);
            Thread.currentThread().interrupt();
            return new Relayed(-1, "interrupted");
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

    void reached(boolean reachable) {
        if (!reachable) {
            outages.incrementAndGet();
        }
        proxyReachable = reachable;
    }

    /**
     * Sends a resync batch and returns the proxy's response; unlike {@link #send}, a failure reaches the caller (R-RSY-2).
     * It waits the dispatch timeout, as a live dispatch does, so the guard's locks last no longer (R-RSY-10, D-269).
     */
    HttpResponse<String> resync(byte[] body) throws IOException, InterruptedException {
        return http.send(request(body, config.dispatchTimeout()), HttpResponse.BodyHandlers.ofString());
    }

    // R-TRC-1: the context of the current span, which is the dispatch span
    private HttpRequest request(byte[] body, Duration timeout) {
        HttpRequest.Builder request = HttpRequest.newBuilder(config.eventsUrl())
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + config.secret())
                .header(WireHeaders.KEYCLOAK_VERSION, Version.VERSION)
                .header(WireHeaders.SWITCHYARD_VERSION, Switchyard.VERSION)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        Tracing.inject(request);
        return request.build();
    }

    private static String abbreviate(String text) {
        return text.length() <= 500 ? text : text.substring(0, 500) + "...";
    }

    // R-SPI-25: the line carries the resync request that heals the batch, unless the outbox keeps the batch (R-SPI-84)
    private void dispatchFailed(BatchSummary summary, String reason, SwitchyardMetrics.Failure failure, boolean outboxed) {
        metrics.sendFailed(failure);
        long failures = dispatchFailures.incrementAndGet();
        if (outboxed) {
            LOG.debugf("Dispatch failed for %s: %s; writing it to the outbox", summary, reason);
        } else {
            LOG.warnf("Dispatch failed for %s: %s; to resync, send %s", summary, reason, json(summary.resync()));
        }
        LOG.debugf("Dispatch failures: %d", failures);
    }

    private static String json(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    // R-SPI-31: the line carries the resync request that heals the batch if it overtook an older snapshot (L-18); R-SPI-72: the outbox keeps it
    void guardTimedOut(BatchSummary summary, boolean outboxed) {
        long timeouts = guardTimeouts.incrementAndGet();
        if (outboxed) {
            LOG.debugf("Guard timed out for %s, writing it to the outbox", summary);
        } else {
            LOG.warnf("Guard timed out for %s, sending it unguarded; to resync, send %s", summary, json(summary.resync()));
        }
        LOG.debugf("Guard timeouts: %d", timeouts);
    }

    // R-SPI-76
    void heldBack(BatchSummary summary, int owners) {
        LOG.debugf("%d entities of %s have pending outbox entries, writing it to the outbox", owners, summary);
    }

    // R-SPI-84: an entry that cannot be written or committed leaves the log line of R-SPI-12
    void outboxFailed(BatchSummary summary, RuntimeException e) {
        outboxFailures.incrementAndGet();
        LOG.warnf("Could not write %s to the outbox: %s; to resync, send %s", summary, e.toString(), json(summary.resync()));
    }

    // R-SPI-29
    void sentWithoutRows(BatchSummary summary) {
        long count = withoutRows.incrementAndGet();
        LOG.debugf("No stored rows to lock for %s, sending it unguarded; batches without rows: %d", summary, count);
    }

    void captureFailed(String realm, String targets, RuntimeException e) {
        long failures = captureFailures.incrementAndGet();
        LOG.warnf("Capture failed in realm %s for %s: %s", realm, targets, e.toString());
        LOG.debugf("Capture failures: %d", failures);
    }

    public long dispatchFailures() {
        return dispatchFailures.get();
    }

    public long captureFailures() {
        return captureFailures.get();
    }

    public long guardTimeouts() {
        return guardTimeouts.get();
    }

    public long sentWithoutRows() {
        return withoutRows.get();
    }

    public long outboxFailures() {
        return outboxFailures.get();
    }
}
