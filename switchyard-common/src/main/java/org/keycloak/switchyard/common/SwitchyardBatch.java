// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * The envelope of the items one Keycloak transaction captured (R-WIRE-1).
 *
 * @param sourceVersion the full Keycloak version of the node that built the batch; mandatory (D-65, D-70)
 * @param keyId the ID of the key that encrypted the items' bodies, which the key does not reveal (R-SPI-67)
 * @param createdAt epoch milliseconds
 * @param userIds    the IDs of all users the items name
 * @param sessionIds the IDs of all sessions the items touch; absent means none (C-8)
 * @param singleUseKeys the hashes of the single-use keys the items touch, see {@link SingleUseKeys}; absent means none
 * @param resync     whether a resync built the batch; absent means it was captured from events (R-WIRE-8)
 * @param unguarded  whether the source sent the batch without the row lock; absent means guarded (R-WIRE-11)
 * @param recordingEpoch the UUID of the recording cycle that captured the items; it stays the same through retries, spill, replays, rebatching and echoes,
 *                   and work of different epochs is never combined; a resync carries the epoch of its request (R-WIRE-17)
 * @param attemptId  the UUID of one dispatch attempt, new on every retry; it is neither the batch ID, which the controller changes when it rebuilds a batch,
 *                   nor an item's obligation (R-WIRE-18)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SwitchyardBatch(
        int schemaVersion,
        UUID batchId,
        ClusterName sourceCluster,
        String sourceVersion,
        String keyId,
        String realm,
        long createdAt,
        List<String> userIds,
        List<String> sessionIds,
        List<String> singleUseKeys,
        List<SwitchyardItem> items,
        Boolean resync,
        Boolean unguarded,
        String recordingEpoch,
        UUID attemptId) {

    public static final int SCHEMA_VERSION = 4;

    /** The same batch with another batch ID and items: every other field, including the recording epoch, stays (R-WIRE-17, R-WIRE-18). */
    public SwitchyardBatch rebuilt(UUID newBatchId, List<SwitchyardItem> newItems) {
        return new SwitchyardBatch(schemaVersion, newBatchId, sourceCluster, sourceVersion, keyId, realm, createdAt, userIds, sessionIds, singleUseKeys,
                newItems, resync, unguarded, recordingEpoch, attemptId);
    }
}
