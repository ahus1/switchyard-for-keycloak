// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Counters of one target's queue (R-STA-1).
 *
 * @param pending           batches that wait for a claim, including backed-off ones
 * @param inFlight          batches that are claimed and not yet completed or released
 * @param failed            every batch that failed since the proxy started (R-STA-25)
 * @param failedOmitted     the failed batches the list of failed batches left out since it was last cleared (R-STA-25)
 * @param failedOpen        the failed batches not yet cleared, the list's size plus {@code failedOmitted}, which the verdict and the advice use (D-283)
 * @param rejected          batches refused because the queue was full (R-DLV-10)
 * @param droppedItems      items dropped from batches queued for this target because a logout supersedes them (R-PRX-26)
 * @param echoedLogouts     logouts queued for this target as the echo of a logout that came from it (R-PRX-27, D-55)
 * @param openBytes         the JSON size of the pending and in-flight batches, in memory and in the spill, as the queue counts it against its limit (R-DLV-10)
 * @param oldestPendingSeqId the lowest {@code seqId} among pending and in-flight batches
 * @param oldestPendingAcceptedAt when the proxy accepted the oldest pending or in-flight batch
 * @param memoryBytes       the JSON size of the batches in memory, which counts against {@code switchyard.queue.memory-size} (R-PRX-68)
 * @param spilledBytes      the JSON size of the batches handed to the spill's writer or written and not yet read back (R-PRX-70)
 * @param diskBytes         the bytes the target's spill segments take on disk, from counters (R-MET-23)
 * @param unreadBytes      the bytes of complete records in the spill not yet read back, from counters (R-MET-23)
 * @param spilledBatches    their number; the pending count includes them
 * @param behindSpill       whether the cluster is behind its spill (D-226)
 * @param spilling          whether the target's queue spills now (R-STA-23)
 * @param spillFault        the fault of a spill with a record that could not be read, which stops the queue's delivery until the controller restarts, or null (R-PRX-80)
 * @param parkedKeys        the keys of state snapshots that the cluster wrote while behind its spill and that are not yet answered, in its key file or on their way to it (R-PRX-85)
 * @param lostKeys          the keys that could not be written (R-PRX-85)
 * @param keyBytes          the bytes of the key file the writer has written, which count towards the queue's maximum
 * @param behindSpillItems  the items of the cluster, as a source, that arrived while it was behind its spill, by type and action (R-MET-24)
 * @param lastError         the most recent error text given to {@code release} or a failed {@code complete}, or null
 */
public record TargetStats(
        long pending,
        long inFlight,
        long delivered,
        long failed,
        long failedOmitted,
        long failedOpen,
        long rejected,
        long droppedItems,
        long echoedLogouts,
        long openBytes,
        OptionalLong oldestPendingSeqId,
        Optional<Instant> oldestPendingAcceptedAt,
        long memoryBytes,
        long spilledBytes,
        long diskBytes,
        long unreadBytes,
        long spilledBatches,
        boolean behindSpill,
        boolean spilling,
        SpillFault spillFault,
        long parkedKeys,
        long lostKeys,
        long keyBytes,
        Map<ItemAction, Long> behindSpillItems,
        String lastError) {

    /**
     * The fault of a spill (R-PRX-80).
     *
     * @param cause         why the record could not be read
     * @param since         when the reader found it
     * @param unreadBatches the batches the spill held then
     */
    public record SpillFault(String cause, Instant since, long unreadBatches) {
    }

    /** The tags of the counter of the items of a cluster behind its spill. */
    public record ItemAction(String type, SwitchyardEventStore.BehindAction action) {
    }
}
