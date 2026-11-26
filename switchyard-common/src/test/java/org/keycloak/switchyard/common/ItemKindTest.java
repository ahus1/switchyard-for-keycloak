// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;

import org.junit.jupiter.api.Test;

class ItemKindTest {

    @Test
    void mapsEachTypeAsTheArchitectureGuide() {
        Map<String, ItemKind> expected = Map.ofEntries(
                Map.entry("USER_UPSERT", ItemKind.STATE_SNAPSHOT),
                Map.entry("FEDERATED_USER_UPSERT", ItemKind.STATE_SNAPSHOT),
                Map.entry("SESSION_SYNC", ItemKind.STATE_SNAPSHOT),
                Map.entry("USER_SESSIONS", ItemKind.STATE_SNAPSHOT),
                Map.entry("SINGLE_USE_PUT", ItemKind.STATE_SNAPSHOT),
                Map.entry("SESSION_LOGOUT", ItemKind.TERMINAL),
                Map.entry("USER_LOGOUT", ItemKind.TERMINAL),
                Map.entry("GRANT_REVOKE", ItemKind.TERMINAL),
                Map.entry("TOKEN_REVOKE", ItemKind.TERMINAL),
                Map.entry("SINGLE_USE_REMOVE", ItemKind.TERMINAL),
                Map.entry("USER_DELETE", ItemKind.TERMINAL),
                Map.entry("STORED_EVENT", ItemKind.APPEND_ONLY),
                Map.entry("STORED_ADMIN_EVENT", ItemKind.APPEND_ONLY));
        expected.forEach((type, kind) -> assertEquals(kind, ItemKind.of(type), type));
    }

    @Test
    void anUnknownTypeIsASnapshot() {
        assertEquals(ItemKind.STATE_SNAPSHOT, ItemKind.of("SOMETHING_NEW"));
    }
}
