// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;

/**
 * The fields of an item that the proxy reads, in the clear next to its encrypted body; each type sets only its own (D-106).
 */
public record ClearFields(
        String userId,
        String sessionId,
        Boolean offline,
        List<String> clientIds,
        String clientId,
        String keyHash,
        Long expiry,
        String tokenId,
        String eventId,
        String eventType,
        Long time) {

    public static final ClearFields NONE = new ClearFields(null, null, null, null, null, null, null, null, null, null, null);
}
