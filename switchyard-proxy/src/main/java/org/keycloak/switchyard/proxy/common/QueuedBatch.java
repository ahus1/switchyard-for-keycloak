// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import java.time.Instant;

import io.opentelemetry.context.Context;
import org.keycloak.switchyard.common.SwitchyardBatch;

/**
 * A batch the caller holds the claim on, with its assigned {@code seqId} and the trace context of its ingestion, which is kept in memory only (R-TRC-2).
 *
 * @param acceptedAt when the proxy accepted the batch
 * @param fresh      whether the batch found no batch of its target waiting when the proxy accepted it, so its replication lag counts (R-MET-11, D-217)
 * @param draining   whether a switch was draining when the proxy accepted the batch
 * @param failedAttempts how many delivery attempts of the batch failed so far, from which the delivery computes the backoff (R-PRX-108, D-287); zero for a batch read back from the spill
 */
public record QueuedBatch(long seqId, SwitchyardBatch batch, Context context, Instant acceptedAt, boolean fresh, boolean draining, int failedAttempts) {
}
