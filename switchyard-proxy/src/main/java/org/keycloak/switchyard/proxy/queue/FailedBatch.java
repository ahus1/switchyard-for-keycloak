// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import java.util.List;
import java.util.UUID;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.context.Context;
import org.keycloak.switchyard.common.BatchSummary;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SwitchyardBatch;

/**
 * A batch whose delivery failed for good; it carries no item contents and no resync body (R-STA-1, R-LOG-13), only what finds its changes in the
 * source's outbox, which learns the failure of each entry (R-DLV-32).
 *
 * @param entries the obligation IDs of its items, which the source's outbox administration lists (R-APL-33); none for a resync batch
 * @param traceId the trace of its ingest, {@code null} when it has none
 */
public record FailedBatch(long seqId, UUID batchId, String realm, ClusterName sourceCluster, String reason, List<String> entries, String traceId) {

    /** The most entry IDs a log line lists; the status lists all. */
    static final int LOGGED_ENTRIES = 100;

    public FailedBatch {
        entries = entries == null ? List.of() : List.copyOf(entries);
    }

    public static FailedBatch of(long seqId, SwitchyardBatch batch, String reason, Context context) {
        SpanContext span = context == null ? SpanContext.getInvalid() : Span.fromContext(context).getSpanContext();
        return new FailedBatch(seqId, batch.batchId(), batch.realm(), batch.sourceCluster(), reason,
                BatchSummary.of(batch.batchId(), batch.realm(), batch.items()).entries(), span.isValid() ? span.getTraceId() : null);
    }

    /** The source's outbox entries and the trace, for a log line. */
    public String diagnostics() {
        String trace = traceId == null ? "" : ", trace " + traceId;
        if (entries.isEmpty()) {
            return "no outbox entries" + trace;
        }
        String listed = String.join(", ", entries.subList(0, Math.min(entries.size(), LOGGED_ENTRIES)));
        String more = entries.size() > LOGGED_ENTRIES ? " and " + (entries.size() - LOGGED_ENTRIES) + " more" : "";
        return "outbox of " + sourceCluster + ", entries " + listed + more + trace;
    }
}
