// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * All sessions of a user on the source; the target removes the user's sessions it does not list (R-WIRE-9, D-28).
 *
 * @param online the IDs of the user's online sessions
 * @param offline the IDs of the user's offline sessions
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record UserSessions(String userId, List<String> online, List<String> offline) implements SwitchyardPayload {

    public static final String TYPE = "USER_SESSIONS";
}
