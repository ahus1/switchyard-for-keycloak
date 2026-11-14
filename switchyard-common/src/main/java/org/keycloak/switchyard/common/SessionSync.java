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
        Map<String, String> notes,
        List<ClientSessionSnapshot> clientSessions) implements SwitchyardPayload {

    public static final String TYPE = "SESSION_SYNC";
}
