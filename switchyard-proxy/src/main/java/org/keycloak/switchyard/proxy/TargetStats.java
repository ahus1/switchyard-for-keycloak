// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Counters of one target's queue (R-STA-1).
 *
 * @param pending           batches that wait for a claim, including backed-off ones
 * @param inFlight          batches that are claimed and not yet completed or released
 * @param rejected          batches refused because the queue was full (R-DLV-10)
 * @param droppedItems      items dropped from batches queued for this target because a logout supersedes them (R-PRX-26)
 * @param echoedLogouts     logouts queued for this target as the echo of a logout that came from it (R-PRX-27, D-55)
 * @param openBytes         the JSON size of the pending and in-flight batches, in memory and in the spill, as the queue counts it against its limit (R-DLV-10)
 * @param oldestPendingSeqId the lowest {@code seqId} among pending and in-flight batches
 * @param oldestPendingAcceptedAt when the proxy accepted the oldest pending or in-flight batch
 * @param memoryBytes       the JSON size of the batches in memory, which counts against {@code switchyard.queue.memory-size} (R-PRX-68)
 * @param spilledBytes      the JSON size of the batches handed to the spill's writer or written and not yet read back (R-PRX-70)
 * @param spilledBatches    their number; the pending count includes them
 * @param lostBatches       the batches lost to a spill that could not be read (R-PRX-80)
 * @param lastError         the most recent error text given to {@code release} or a failed {@code complete}, or null
 */
public record TargetStats(
        long pending,
        long inFlight,
        long delivered,
        long failed,
        long rejected,
        long droppedItems,
        long echoedLogouts,
        long openBytes,
        OptionalLong oldestPendingSeqId,
        Optional<Instant> oldestPendingAcceptedAt,
        long memoryBytes,
        long spilledBytes,
        long spilledBatches,
        long lostBatches,
        String lastError) {
}
