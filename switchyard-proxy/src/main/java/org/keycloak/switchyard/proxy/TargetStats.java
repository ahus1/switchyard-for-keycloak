// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.util.OptionalLong;

/**
 * Counters of one target's queue (R-STA-1).
 *
 * @param pending           batches that wait for a claim, including backed-off ones
 * @param inFlight          batches that are claimed and not yet completed or released
 * @param rejected          batches refused because the queue was full (R-DLV-10)
 * @param oldestPendingSeqId the lowest {@code seqId} among pending and in-flight batches
 * @param lastError         the most recent error text given to {@code release} or a failed {@code complete}, or null
 */
public record TargetStats(
        long pending,
        long inFlight,
        long delivered,
        long failed,
        long rejected,
        OptionalLong oldestPendingSeqId,
        String lastError) {
}
