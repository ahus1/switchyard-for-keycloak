// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import io.opentelemetry.context.Context;
import org.keycloak.switchyard.common.SwitchyardBatch;

/** A batch the caller holds the claim on, with its assigned {@code seqId} and the trace context of its ingestion, which is kept in memory only (R-TRC-2). */
public record QueuedBatch(long seqId, SwitchyardBatch batch, Context context) {
}
