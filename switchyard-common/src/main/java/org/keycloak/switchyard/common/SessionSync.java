// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Creates or updates a user session with the same ID (R-SPI-7).
 *
 * @param started            user session start, epoch seconds
 * @param lastSessionRefresh epoch seconds
 * @param state              the name of Keycloak's {@code UserSessionModel.State}, required (R-SML-3)
 * @param offline            whether the item is for the offline session with this ID; absent means the online one (R-WIRE-7)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SessionSync(
        String sessionId,
        String userId,
        String loginUsername,
        String ipAddress,
        String authMethod,
        Boolean rememberMe,
        Integer started,
        Integer lastSessionRefresh,
        String state,
        Map<String, String> notes,
        List<ClientSessionSnapshot> clientSessions,
        Boolean offline) implements SwitchyardPayload {

    public static final String TYPE = "SESSION_SYNC";

    /** An online session. */
    public SessionSync(String sessionId, String userId, String loginUsername, String ipAddress, String authMethod, Boolean rememberMe, Integer started,
            Integer lastSessionRefresh, String state, Map<String, String> notes, List<ClientSessionSnapshot> clientSessions) {
        this(sessionId, userId, loginUsername, ipAddress, authMethod, rememberMe, started, lastSessionRefresh, state, notes, clientSessions, null);
    }
}
