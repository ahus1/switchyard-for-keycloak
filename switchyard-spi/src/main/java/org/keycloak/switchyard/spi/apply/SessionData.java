// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import java.util.List;
import java.util.Map;

/**
 * A user session as it exists on the source cluster, with its original times (D-7).
 */
public record SessionData(
        String id,
        String userId,
        String loginUsername,
        String ipAddress,
        String authMethod,
        boolean rememberMe,
        int started,
        int lastSessionRefresh,
        Map<String, String> notes,
        List<ClientSessionData> clientSessions) {

    public record ClientSessionData(
            String clientId,
            String redirectUri,
            String action,
            int timestamp,
            Map<String, String> notes) {
    }
}
