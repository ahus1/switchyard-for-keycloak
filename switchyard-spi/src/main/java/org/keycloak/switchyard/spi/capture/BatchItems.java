// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.util.List;
import java.util.Objects;

import org.keycloak.switchyard.common.GrantRevoke;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SingleUseKeys;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.common.SingleUseRemove;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.TokenRevoke;
import org.keycloak.switchyard.common.UserLogout;
import org.keycloak.switchyard.common.UserSessions;

/** The keys a batch envelope names for the controller's ordering (C-8, R-WIRE-6). */
final class BatchItems {

    private BatchItems() {
    }

    static List<String> userIds(List<SwitchyardPayload> items) {
        return items.stream().map(SwitchyardPayload::userId).filter(Objects::nonNull).distinct().toList();
    }

    // C-8: the proxy orders batches that share a session as it does for a user
    static List<String> sessionIds(List<SwitchyardPayload> items) {
        return items.stream()
                .map(item -> switch (item) {
                    case SessionSync sync -> sync.sessionId();
                    case SessionLogout logout -> logout.sessionId();
                    default -> null;
                })
                .filter(Objects::nonNull)
                .distinct()
                .toList();
    }

    // CA-9: the proxy orders by the key's hash, which does not reveal the key
    static List<String> singleUseKeys(List<SwitchyardPayload> items) {
        List<String> hashes = items.stream()
                .map(item -> switch (item) {
                    case SingleUsePut put -> SingleUseKeys.hash(put.key());
                    case SingleUseRemove remove -> SingleUseKeys.hash(remove.key());
                    case TokenRevoke revoke -> SingleUseKeys.revokedTokenHash(revoke.tokenId());
                    default -> null;
                })
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        return hashes.isEmpty() ? null : hashes;
    }

    /** Whether the item acts on its user's row, so a deletion of the user in the same group makes it moot. */
    static boolean needsUser(SwitchyardPayload item) {
        return item instanceof UserLogout || item instanceof GrantRevoke || item instanceof UserSessions;
    }
}
