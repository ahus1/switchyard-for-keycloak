// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * The envelope of the items one Keycloak transaction captured (R-WIRE-1).
 *
 * @param createdAt epoch milliseconds
 * @param userIds   the IDs of all users the items touch
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SwitchyardBatch(
        int schemaVersion,
        UUID batchId,
        ClusterName sourceCluster,
        String realm,
        long createdAt,
        List<String> userIds,
        List<SwitchyardPayload> items) {

    public static final int SCHEMA_VERSION = 1;
}
