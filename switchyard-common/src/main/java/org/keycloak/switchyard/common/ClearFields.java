// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The fields of an item that the proxy reads, in the clear next to its encrypted body; each type sets only its own (D-106).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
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

    /** No clear fields, which an absent {@code clear} object also means. */
    public static final ClearFields NONE = new ClearFields(null, null, null, null, null, null, null, null, null, null, null);

    /** The clear fields of a payload: its user and what the proxy needs to order, hold, drop and report it (R-WIRE-16). */
    public static ClearFields of(SwitchyardPayload payload) {
        return switch (payload) {
            case SessionSync s -> new ClearFields(s.userId(), s.sessionId(), s.offline(),
                    s.clientSessions() == null ? null : s.clientSessions().stream().map(ClientSessionSnapshot::clientId).toList(),
                    null, null, null, null, null, null, null);
            case SessionLogout l -> new ClearFields(l.userId(), l.sessionId(), l.offline(), null, null, null, null, null, null, null, null);
            case GrantRevoke g -> new ClearFields(g.userId(), null, null, null, g.clientId(), null, null, null, null, null, null);
            case SingleUsePut p -> new ClearFields(null, null, null, null, null, SingleUseKeys.hash(p.key()), p.expiresAt(), null, null, null, null);
            case SingleUseRemove r -> new ClearFields(null, null, null, null, null, SingleUseKeys.hash(r.key()), null, null, null, null, null);
            case TokenRevoke t -> new ClearFields(null, null, null, null, null, null, t.expiresAt(), t.tokenId(), null, null, null);
            case StoredEvent e -> new ClearFields(null, null, null, null, null, null, null, null, e.event().id(), e.event().type(), e.event().time());
            case StoredAdminEvent e -> new ClearFields(null, null, null, null, null, null, null, null, e.event().id(), e.event().operationType(),
                    e.event().time());
            case UserUpsert u -> user(u.userId());
            case FederatedUserUpsert u -> user(u.userId());
            case UserDelete d -> user(d.userId());
            case UserLogout l -> user(l.userId());
            case UserSessions s -> user(s.userId());
        };
    }

    private static ClearFields user(String userId) {
        return new ClearFields(userId, null, null, null, null, null, null, null, null, null, null);
    }
}
