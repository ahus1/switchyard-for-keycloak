// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Removes a user session if it exists (R-SPI-3, R-SPI-21).
 *
 * @param userId  the session's user, or {@code null} when the source cannot find it (R-SPI-21)
 * @param offline whether the item is for the offline session with this ID; absent means the online one (R-WIRE-7)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SessionLogout(String sessionId, String userId, Boolean offline) implements SwitchyardPayload {

    public static final String TYPE = "SESSION_LOGOUT";

    /** An online session. */
    public SessionLogout(String sessionId, String userId) {
        this(sessionId, userId, null);
    }
}
