// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The key of a state snapshot from a cluster behind its spill, kept for a resync once that cluster has caught up (R-PRX-82, R-PRX-85).
 *
 * @param sessionId the session of a {@code SESSION_SYNC}, or {@code null} for the user's snapshots
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ParkedKey(String realm, String userId, String sessionId) {

    public ParkedKey {
        Objects.requireNonNull(realm, "realm");
    }
}
