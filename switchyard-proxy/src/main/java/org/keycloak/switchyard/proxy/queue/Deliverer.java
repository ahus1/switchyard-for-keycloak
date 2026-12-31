// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.PoolOptions;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.ApplyAnswer;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CrossingChange;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.MissingReference;
import org.keycloak.switchyard.common.WireHeaders;
import org.keycloak.switchyard.proxy.common.ClusterVersions;
import org.keycloak.switchyard.proxy.common.HttpClients;
import org.keycloak.switchyard.proxy.common.QueuedBatch;
import org.keycloak.switchyard.proxy.common.RateLimitedLog;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.common.Tracing;

/**
 * Sends one claimed batch to the target's apply endpoint and records the result in the store (R-DLV-3 … R-DLV-5).
 * Both the {@link DeliveryWorker} and the synchronous path of {@code Ingestion} use it, and they share the per-target concurrency limit (C-8).
 */
@ApplicationScoped
public class Deliverer {

    private static final Logger LOG = Logger.getLogger(Deliverer.class);
    private static final long APPLY_MARGIN_MILLIS = 5_000;

    private final Vertx vertx;
    private final SwitchyardConfig config;
    private final SwitchyardEventStore store;
    private final ObjectMapper mapper;
    private final ClusterVersions versions;
    private final Tracing tracing;
    private final QueueMetrics metrics;
    private final WebClient client;
    private final Map<ClusterName, AtomicInteger> slots = new EnumMap<>(ClusterName.class);
    private final RateLimitedLog failureLog = new RateLimitedLog(LOG);
    private final Object claimLock = new Object();
    private final List<Consumer<ClusterName>> finishedListeners = new CopyOnWriteArrayList<>();

    @Inject
    public Deliverer(Vertx vertx, SwitchyardConfig config, SwitchyardEventStore store, ObjectMapper mapper, ClusterVersions versions, Tracing tracing,
            QueueMetrics metrics) {
        this.vertx = vertx;
        this.config = config;
        this.store = store;
        this.mapper = mapper;
        this.versions = versions;
        this.tracing = tracing;
        this.metrics = metrics;
        var clientOptions = new WebClientOptions();
        this.client = WebClient.wrap(HttpClients.create(vertx, clientOptions,
                new PoolOptions().setHttp1MaxSize(config.delivery().concurrency()),
                config.connection().maxLifetime(), config.delivery().requestTimeout()), clientOptions);
        for (ClusterName name : ClusterName.values()) {
            slots.put(name, new AtomicInteger());
        }
        store.onWriteFailed(this::writeFailed);
    }

    @PreDestroy
    public void close() {
        client.close();
    }

    /**
     * Held while claiming batches, so that the worker cannot claim a batch between the moment ingestion stores it and claims it for synchronous delivery.
     * Nothing under it blocks.
     */
    public Object claimLock() {
        return claimLock;
    }

    /** Takes up to {@code max} of the target's free delivery slots and returns how many it took. */
    public int acquireSlots(ClusterName target, int max) {
        AtomicInteger used = slots.get(target);
        int limit = config.delivery().concurrency();
        while (true) {
            int current = used.get();
            int taken = Math.min(max, limit - current);
            if (taken <= 0) {
                return 0;
            }
            if (used.compareAndSet(current, current + taken)) {
                return taken;
            }
        }
    }

    public void releaseSlots(ClusterName target, int count) {
        if (count > 0) {
            slots.get(target).addAndGet(-count);
        }
    }

    /** Runs the listener after every finished attempt, whatever its outcome. */
    void onFinished(Consumer<ClusterName> listener) {
        finishedListeners.add(listener);
    }

    /**
     * Sends a batch the caller holds the claim and one delivery slot for; the slot is released when the attempt ends.
     * The future completes after the store is updated with {@code APPLIED}, {@code FAILED}, or {@code QUEUED} for a retry, and never fails.
     */
    public Future<DeliveryOutcome> send(ClusterName target, QueuedBatch queued) {
        long started = System.nanoTime();
        Span span = tracing.startDeliver(target, queued);
        Future<HttpResponse<Buffer>> response;
        try {
            var request = client.postAbs(applyUrl(target, queued))
                    .putHeader("Authorization", "Bearer " + config.secret())
                    .putHeader("Content-Type", "application/json")
                    .putHeader(WireHeaders.APPLY_BY, String.valueOf(applyBy(System.currentTimeMillis(), config.delivery().requestTimeout())))
                    .timeout(config.delivery().requestTimeout().toMillis());
            tracing.headers(span).forEach(request::putHeader);
            response = request.sendBuffer(Buffer.buffer(mapper.writeValueAsBytes(queued.batch())));
        } catch (Exception e) {
            response = Future.failedFuture(e);
        }
        return response.transform(result -> Future.succeededFuture(finish(target, queued, span, started, result.succeeded() ? result.result() : null,
                result.cause())));
    }

    /**
     * The time after which the target must not apply the batch: before the proxy gives up on the request, by five seconds for the clocks and the
     * commit, or by half a request timeout shorter than ten seconds (R-DLV-18, D-265).
     */
    static long applyBy(long now, Duration requestTimeout) {
        long timeout = requestTimeout.toMillis();
        return now + timeout - Math.min(APPLY_MARGIN_MILLIS, timeout / 2);
    }

    private String applyUrl(ClusterName target, QueuedBatch queued) {
        String realm = URLEncoder.encode(queued.batch().realm(), StandardCharsets.UTF_8).replace("+", "%20");
        return config.clusters().of(target).url().toString().replaceAll("/+$", "") + "/realms/" + realm + "/switchyard/apply";
    }

    private DeliveryOutcome finish(ClusterName target, QueuedBatch queued, Span span, long started, HttpResponse<Buffer> response, Throwable cause) {
        long seqId = queued.seqId();
        DeliveryOutcome outcome;
        DeliveryOutcome answer = null;
        String spanOutcome = "retry";
        try {
            CrossingChange.Refusal refusal = response != null && response.statusCode() == 409 ? crossingRefusal(response) : null;
            MissingReference.Refusal missing = response != null && response.statusCode() == 409 && refusal == null ? missingRefusal(response) : null;
            if (response != null && (response.statusCode() == 200 || response.statusCode() == 422 || missing != null)) {
                versions.record(target, response::getHeader);
            }
            if (response != null && response.statusCode() == 200) {
                List<ApplyAnswer.Listing> listed = listings(response, seqId);
                store.applied(seqId, listed);
                // the deliver span is current while the lag is recorded, so the lag's histogram carries its trace as an exemplar (D-230)
                try (Scope ignored = span.makeCurrent()) {
                    metrics.replicated(target, queued);
                }
                outcome = DeliveryOutcome.APPLIED;
                // the lists reach the source only with the outcome's callback, as the answer to its dispatch has no room for them
                answer = listed.isEmpty() ? null : DeliveryOutcome.QUEUED;
                spanOutcome = "applied";
            } else if (refusal != null) {
                LOG.debugf("Cluster %s returned batch %s (seqId %d): %d updates cross its changes; the source decides what to send again", target,
                        queued.batch().batchId(), seqId, refusal.changes().size());
                store.returned(seqId, refusal.changes());
                outcome = DeliveryOutcome.QUEUED;
                spanOutcome = "returned";
            } else if (missing != null) {
                LOG.debugf("Cluster %s returned batch %s (seqId %d): an item names %s %s, which it lacks; the source sends the group again", target,
                        queued.batch().batchId(), seqId, missing.kind(), missing.name());
                store.returned(seqId, missing);
                outcome = DeliveryOutcome.QUEUED;
                spanOutcome = "returned";
            } else if (response != null && response.statusCode() == 422) {
                String reason = rejectionReason(response);
                LOG.errorf("Cluster %s rejected batch %s (seqId %d): %s; the source's outbox keeps its entries as dead letters (%s)", target, queued.batch().batchId(), seqId, reason,
                        FailedBatch.of(seqId, queued.batch(), reason, queued.context()).diagnostics());
                store.complete(seqId, DeliveryOutcome.FAILED, reason);
                outcome = DeliveryOutcome.FAILED;
                spanOutcome = "failed";
            } else {
                String error = response != null ? "HTTP " + response.statusCode() : String.valueOf(cause);
                Duration backoff = backoff(queued.failedAttempts() + 1);
                String kind = response != null ? String.valueOf(response.statusCode()) : errorKind(cause);
                if (!failureLog.warn(target + " " + kind, "Delivery to cluster %s failed with %s (seqId %d), retrying in %d ms", target, kind, seqId, backoff.toMillis())) {
                    LOG.debugf("Delivery of seqId %d to %s failed, retrying in %s: %s", seqId, target, backoff, error);
                }
                store.release(seqId, backoff, error);
                vertx.setTimer(backoff.toMillis() + 5, id -> notifyFinished(target));
                outcome = DeliveryOutcome.QUEUED;
            }
        } catch (RuntimeException e) {
            LOG.errorf(e, "Cannot record the delivery result of seqId %d", seqId);
            outcome = DeliveryOutcome.QUEUED;
        } finally {
            tracing.endDeliver(span, spanOutcome);
            metrics.slotUsed(target, System.nanoTime() - started);
            releaseSlots(target, 1);
        }
        if (!"returned".equals(spanOutcome)) {
            metrics.attempt(target, outcome);
        }
        notifyFinished(target);
        return answer != null ? answer : outcome;
    }

    /** The refused updates of a {@code 409 CROSSING_CHANGE}; null for any other {@code 409}, which the proxy retries as before (R-DLV-5, R-DLV-34). */
    private CrossingChange.Refusal crossingRefusal(HttpResponse<Buffer> response) {
        try {
            CrossingChange.Refusal refusal = mapper.readValue(response.bodyAsBuffer().getBytes(), CrossingChange.Refusal.class);
            return CrossingChange.Refusal.ERROR.equals(refusal.error()) ? refusal : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** The refusal of a {@code 409 missing_reference}; null for any other {@code 409}. */
    private MissingReference.Refusal missingRefusal(HttpResponse<Buffer> response) {
        try {
            MissingReference.Refusal refusal = mapper.readValue(response.bodyAsBuffer().getBytes(), MissingReference.Refusal.class);
            return MissingReference.Refusal.ERROR.equals(refusal.error()) && refusal.kind() != null && refusal.name() != null ? refusal : null;
        } catch (Exception e) {
            return null;
        }
    }

    private List<ApplyAnswer.Listing> listings(HttpResponse<Buffer> response, long seqId) {
        Buffer body = response.bodyAsBuffer();
        if (body == null || body.length() == 0) {
            return List.of();
        }
        try {
            return mapper.readValue(body.getBytes(), ApplyAnswer.class).items();
        } catch (Exception e) {
            LOG.warnf("Cannot read the lists in the answer to seqId %d, so its outcome carries none: %s", seqId, e.toString());
            return List.of();
        }
    }

    /** Gives up the target's batches that failed for longer than the maximum retry time, and logs each without its content (R-DLV-5, R-LOG-13). */
    void expire(ClusterName target, boolean ready) {
        for (FailedBatch batch : store.expire(target, ready, config.delivery().maxRetryTime())) {
            metrics.attempt(target, DeliveryOutcome.FAILED);
            LOG.errorf("Gave up delivering batch %s (seqId %d) to cluster %s: %s; the source's outbox keeps its entries as dead letters (%s)", batch.batchId(), batch.seqId(), target,
                    batch.reason(), batch.diagnostics());
        }
    }

    /** R-PRX-79: a batch whose write to the target's spill failed is counted as failed and logged, as a batch given up is. */
    private void writeFailed(ClusterName target, FailedBatch batch) {
        metrics.attempt(target, DeliveryOutcome.FAILED);
        LOG.errorf("Gave up spilling batch %s (seqId %d) for cluster %s: %s; the source's outbox sends its entries again (%s)", batch.batchId(), batch.seqId(), target,
                batch.reason(), batch.diagnostics());
    }

    private Duration backoff(int attempt) {
        Duration max = config.delivery().maxBackoff();
        Duration delay = config.delivery().initialBackoff();
        for (int i = 1; i < attempt && delay.compareTo(max) < 0; i++) {
            delay = delay.multipliedBy(2);
        }
        return delay.compareTo(max) > 0 ? max : delay;
    }

    private static String errorKind(Throwable cause) {
        for (Throwable t = cause; t != null; t = t.getCause()) {
            if (t instanceof java.util.concurrent.TimeoutException || t instanceof java.net.http.HttpTimeoutException
                    || t.getClass().getSimpleName().contains("Timeout")) {
                return "timeout";
            }
            if (t instanceof java.net.ConnectException || (t.getMessage() != null && t.getMessage().contains("Connection refused"))) {
                return "connection refused";
            }
        }
        return cause == null ? "unknown error" : cause.getClass().getSimpleName();
    }

    private String rejectionReason(HttpResponse<Buffer> response) {
        try {
            JsonNode body = mapper.readTree(response.bodyAsBuffer().getBytes());
            String reason = body.path("reason").asText("not applicable");
            return body.hasNonNull("item") ? "item " + body.get("item").asInt() + ": " + reason : reason;
        } catch (Exception e) {
            return "not applicable";
        }
    }

    private void notifyFinished(ClusterName target) {
        finishedListeners.forEach(listener -> listener.accept(target));
    }
}
