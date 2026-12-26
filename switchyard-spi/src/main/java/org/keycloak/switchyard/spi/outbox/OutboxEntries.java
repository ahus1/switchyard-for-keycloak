// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.outbox;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.common.SingleUseRemove;
import org.keycloak.switchyard.common.StoredAdminEvent;
import org.keycloak.switchyard.common.StoredEvent;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.TokenRevoke;

/**
 * The owner keys of recorded obligations, and the payload of a snapshot obligation that names a user or session and holds no state (R-SPI-73,
 * R-SPI-74).
 */
public final class OutboxEntries {

    private static final ObjectMapper MAPPER = new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL);

    /**
     * The payload of a snapshot obligation: the entity's IDs, as the owner key may be a hash, and the W3C trace context of the request that
     * wrote it, which the relay's span links to (R-TRC-9).
     */
    public record Snapshot(String userId, String sessionId, Boolean offline, String traceparent) {
    }

    private OutboxEntries() {
    }

    /** The owner key of an item and, for a session, the key of its user. */
    public record Owner(String key, String container) {
    }

    // R-SPI-74: a session's obligation names its user
    public static Owner owner(SwitchyardPayload item) {
        return switch (item) {
            case SessionSync sync -> new Owner(OwnerKeys.session(sync.sessionId()), container(sync.userId()));
            case SessionLogout logout -> new Owner(OwnerKeys.session(logout.sessionId()), container(logout.userId()));
            case TokenRevoke revoke -> new Owner(OwnerKeys.token(revoke.tokenId()), null);
            case SingleUsePut put -> new Owner(OwnerKeys.singleUse(put.key()), null);
            case SingleUseRemove remove -> new Owner(OwnerKeys.singleUse(remove.key()), null);
            case StoredEvent stored -> new Owner(OwnerKeys.event(stored.event().id()), null);
            case StoredAdminEvent stored -> new Owner(OwnerKeys.event(stored.event().id()), null);
            default -> {
                if (item.userId() == null) {
                    throw new IllegalArgumentException("an item of type " + SwitchyardItem.typeOf(item) + " without an owner");
                }
                yield new Owner(OwnerKeys.user(item.userId()), null);
            }
        };
    }

    private static String container(String userId) {
        return userId == null ? null : OwnerKeys.user(userId);
    }

    /**
     * The form of a session's obligation of {@code kind}: offline or online, from its snapshot or its sealed item; {@code null} when unreadable or
     * when the obligation names no session (R-APL-13).
     */
    public static Boolean offline(String kind, String sealedItem) {
        if (sealedItem == null) {
            return null;
        }
        try {
            if (SessionSync.TYPE.equals(kind)) {
                return Boolean.TRUE.equals(snapshot(sealedItem).offline());
            }
            SwitchyardItem sealed = MAPPER.readValue(sealedItem, SwitchyardItem.class);
            return sealed.clear() == null ? null : Boolean.TRUE.equals(sealed.clear().offline());
        } catch (JsonProcessingException | IllegalArgumentException e) {
            return null;
        }
    }

    /** The payload of a snapshot obligation. */
    public static Snapshot snapshot(String payload) {
        try {
            return MAPPER.readValue(payload, Snapshot.class);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("the payload is not a Snapshot: " + e.getOriginalMessage(), e);
        }
    }
}
