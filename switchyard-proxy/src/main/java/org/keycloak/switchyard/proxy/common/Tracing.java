// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.keycloak.switchyard.common.BatchSummary;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SwitchyardBatch;

/**
 * The spans of the ingestion and the delivery of a batch and of the hold of a request (R-TRC-2, R-TRC-4, R-TRC-8, D-79).
 * While tracing is disabled ({@code quarkus.otel.sdk.disabled}), every method does nothing, so the proxy records no span and sends no {@code traceparent} (R-TRC-6).
 * No attribute carries a user ID, a session ID, a single-use key or credential material.
 * <p>
 * The outcome of an {@code ingest} span is {@code queued}, {@code applied} or {@code failed} (the outcome of the synchronous delivery when it finished before the forward timeout), or {@code rejected} when the queue is full.
 * The outcome of a {@code deliver} span is {@code applied}, {@code failed} (the cluster rejected the batch) or {@code retry} (the attempt failed and the batch is queued again).
 */
@ApplicationScoped
public class Tracing {

    static final String INGEST = "switchyard ingest";
    static final String DELIVER = "switchyard deliver";
    static final String HOLD = "switchyard hold";
    public static final AttributeKey<Long> SEQ_ID = AttributeKey.longKey("switchyard.seq_id");
    public static final AttributeKey<String> OUTCOME = AttributeKey.stringKey("switchyard.outcome");

    static final AttributeKey<Long> HOLD_KEYS = AttributeKey.longKey("switchyard.hold.keys");
    /** The most ingest spans that a hold links to (R-TRC-8). */
    public static final int MAX_HOLD_LINKS = 10;

    private static final W3CTraceContextPropagator PROPAGATOR = W3CTraceContextPropagator.getInstance();

    private final Tracer tracer;
    private final boolean enabled;

    @Inject
    public Tracing(OpenTelemetry telemetry, @ConfigProperty(name = "quarkus.otel.sdk.disabled", defaultValue = "false") boolean sdkDisabled) {
        this.tracer = telemetry.getTracer("org.keycloak.switchyard.proxy");
        this.enabled = !sdkDisabled;
    }

    /** The context of the {@code traceparent} the request carries; the root context if tracing is disabled or there is none. */
    public Context extract(Function<String, String> headers) {
        if (!enabled) {
            return Context.root();
        }
        return PROPAGATOR.extract(Context.root(), headers, new TextMapGetter<Function<String, String>>() {
            @Override
            public Iterable<String> keys(Function<String, String> carrier) {
                return java.util.List.of("traceparent", "tracestate");
            }

            @Override
            public String get(Function<String, String> carrier, String key) {
                return carrier == null ? null : carrier.apply(key);
            }
        });
    }

    /** Starts {@code switchyard ingest} under {@code parent}; the returned context is the one the queued batch keeps. */
    public Context startIngest(SwitchyardBatch batch, Context parent) {
        if (!enabled) {
            return Context.root();
        }
        Span span = tracer.spanBuilder(INGEST).setParent(parent).startSpan();
        describe(span, batch);
        return parent.with(span);
    }

    public void setSeqId(Context ingest, long seqId) {
        if (enabled) {
            Span.fromContext(ingest).setAttribute(SEQ_ID, seqId);
        }
    }

    public void endIngest(Context ingest, String outcome) {
        end(Span.fromContext(ingest), outcome, false);
    }

    /** Starts {@code switchyard deliver} under the context the batch was queued with; an echo batch goes back to its source. */
    public Span startDeliver(ClusterName target, QueuedBatch queued) {
        if (!enabled) {
            return Span.getInvalid();
        }
        Span span = tracer.spanBuilder(DELIVER).setParent(queued.context()).startSpan();
        describe(span, queued.batch());
        span.setAttribute("switchyard.target", target.name());
        span.setAttribute(SEQ_ID, queued.seqId());
        return span;
    }

    public boolean enabled() {
        return enabled;
    }

    /**
     * Starts {@code switchyard hold} under the current span, the request's server span, with a link to each ingest span of {@code waitsFor} (R-TRC-8);
     * the span ends with {@code released}, or {@code timeout} or {@code overflow}, which are errors.
     */
    public Span startHold(ClusterName target, int keys, List<Context> waitsFor) {
        return startHold(target, keys, waitsFor, null);
    }

    /** As {@link #startHold(ClusterName, int, List)}, from {@code start}: a proxy that learns from the controller that it held a request records the hold from its beginning. */
    public Span startHold(ClusterName target, int keys, List<Context> waitsFor, java.time.Instant start) {
        return startHold(target, keys, waitsFor, start, Context.current());
    }

    /** As above, under {@code parent}, the request's context, which is no longer current where the controller's answer arrives. */
    public Span startHold(ClusterName target, int keys, List<Context> waitsFor, java.time.Instant start, Context parent) {
        if (!enabled) {
            return Span.getInvalid();
        }
        SpanBuilder builder = tracer.spanBuilder(HOLD).setParent(parent);
        for (Context ingest : waitsFor) {
            SpanContext linked = Span.fromContext(ingest).getSpanContext();
            if (linked.isValid()) {
                builder.addLink(linked);
            }
        }
        if (start != null) {
            builder.setStartTimestamp(start);
        }
        Span span = builder.startSpan();
        span.setAttribute("switchyard.target", target.name());
        span.setAttribute(HOLD_KEYS, (long) keys);
        return span;
    }

    /** The {@code traceparent} and {@code tracestate} of the current span, which the hold call carries to the controller; none while tracing is disabled (R-TRC-6). */
    public Map<String, String> currentHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        if (enabled && Span.current().getSpanContext().isValid()) {
            PROPAGATOR.inject(Context.current(), headers, Map::put);
        }
        return headers;
    }

    /** As {@link #currentHeaders()}, of {@code span}, which a call made after the request's context ended still carries, so that the controller's work is its child. */
    public Map<String, String> headersOf(Span span) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (enabled && span.getSpanContext().isValid()) {
            PROPAGATOR.inject(Context.root().with(span), headers, Map::put);
        }
        return headers;
    }

    public void endHold(Span span, String outcome) {
        end(span, outcome, !"released".equals(outcome));
    }

    /**
     * Ends a hold span of a request that was not held, because no batch named its keys, the controller refused the call or could not be reached, with no outcome of R-TRC-8;
     * a refusal or failure sets the status {@code ERROR}.
     */
    public void endUnheld(Span span, boolean error) {
        if (error) {
            span.setStatus(StatusCode.ERROR);
        }
        span.end();
    }

    /** The headers that carry the span's context to the apply endpoint: none for a span that is not recorded. */
    public Map<String, String> headers(Span span) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (enabled && span.getSpanContext().isValid()) {
            PROPAGATOR.inject(Context.root().with(span), headers, Map::put);
        }
        return headers;
    }

    public void endDeliver(Span span, String outcome) {
        end(span, outcome, !"applied".equals(outcome));
    }

    private static void end(Span span, String outcome, boolean error) {
        span.setAttribute(OUTCOME, outcome);
        if (error) {
            span.setStatus(StatusCode.ERROR);
        }
        span.end();
    }

    private static void describe(Span span, SwitchyardBatch batch) {
        span.setAttribute("switchyard.batch.id", batch.batchId().toString());
        span.setAttribute("switchyard.realm", batch.realm());
        span.setAttribute("switchyard.source", batch.sourceCluster().name());
        span.setAttribute("switchyard.target", batch.sourceCluster().peer().name());
        span.setAttribute("switchyard.source_version", batch.sourceVersion());
        span.setAttribute("switchyard.items", BatchSummary.itemCounts(batch.items()));
        span.setAttribute("switchyard.guarded", !Boolean.TRUE.equals(batch.unguarded()));
    }
}
