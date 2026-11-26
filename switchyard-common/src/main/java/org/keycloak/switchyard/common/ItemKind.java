// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.Map;

/** The kinds of item types that the proxy's rules distinguish, as the architecture guide's table lists them (D-221). */
public enum ItemKind {
    /** Replaces an object with the state read on the source cluster, or creates it. */
    STATE_SNAPSHOT,
    /** Ends an object; applied late or twice, it never grants access. */
    TERMINAL,
    /** Adds a record to the event store and changes nothing else. */
    APPEND_ONLY;

    private static final Map<String, ItemKind> KINDS = Map.ofEntries(
            Map.entry(UserUpsert.TYPE, STATE_SNAPSHOT),
            Map.entry(FederatedUserUpsert.TYPE, STATE_SNAPSHOT),
            Map.entry(SessionSync.TYPE, STATE_SNAPSHOT),
            Map.entry(UserSessions.TYPE, STATE_SNAPSHOT),
            Map.entry(SingleUsePut.TYPE, STATE_SNAPSHOT),
            Map.entry(SessionLogout.TYPE, TERMINAL),
            Map.entry(UserLogout.TYPE, TERMINAL),
            Map.entry(GrantRevoke.TYPE, TERMINAL),
            Map.entry(TokenRevoke.TYPE, TERMINAL),
            Map.entry(SingleUseRemove.TYPE, TERMINAL),
            Map.entry(UserDelete.TYPE, TERMINAL),
            Map.entry(StoredEvent.TYPE, APPEND_ONLY),
            Map.entry(StoredAdminEvent.TYPE, APPEND_ONLY));

    /** The item types this version knows. */
    public static java.util.Set<String> types() {
        return KINDS.keySet();
    }

    /** The kind of an item type; a type this version does not know counts as a state snapshot, the side that is never forwarded late (D-229). */
    public static ItemKind of(String type) {
        return KINDS.getOrDefault(type, STATE_SNAPSHOT);
    }
}
