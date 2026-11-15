// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * The envelope of the items one Keycloak transaction captured (R-WIRE-1).
 *
 * @param createdAt epoch milliseconds
 * @param userIds    the IDs of all users the items name
 * @param sessionIds the IDs of all sessions the items touch; absent means none (C-8)
 * @param resync     whether a resync built the batch; absent means it was captured from events (R-WIRE-8)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SwitchyardBatch(
        int schemaVersion,
        UUID batchId,
        ClusterName sourceCluster,
        String realm,
        long createdAt,
        List<String> userIds,
        List<String> sessionIds,
        List<SwitchyardPayload> items,
        Boolean resync) {

    public static final int SCHEMA_VERSION = 1;
}
