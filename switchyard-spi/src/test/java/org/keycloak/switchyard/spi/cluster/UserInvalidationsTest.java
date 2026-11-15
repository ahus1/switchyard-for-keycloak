// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.keycloak.models.cache.infinispan.ClearCacheEvent;
import org.keycloak.models.cache.infinispan.events.CacheKeyInvalidatedEvent;
import org.keycloak.models.cache.infinispan.events.UserCacheRealmInvalidationEvent;
import org.keycloak.models.cache.infinispan.events.UserConsentsUpdatedEvent;
import org.keycloak.models.cache.infinispan.events.UserFullInvalidationEvent;
import org.keycloak.models.cache.infinispan.events.UserUpdatedEvent;

/** Reads Keycloak's own event classes (R-SPI-37, R-SPI-39). */
class UserInvalidationsTest {

    @Test
    void userEventsNameTheUserAndTheRealmWhereTheyCarryIt() {
        UserInvalidations invalidations = UserInvalidations.of(UserInvalidations.USER_INVALIDATION_EVENTS, List.of(
                UserConsentsUpdatedEvent.create("user-1"),
                UserUpdatedEvent.create("user-1", "one", null, "realm-1"),
                UserFullInvalidationEvent.create("user-2", "two", null, "realm-1", false, Stream.empty()),
                UserConsentsUpdatedEvent.create("user-2"),
                new CacheKeyInvalidatedEvent("key-1"),
                UserCacheRealmInvalidationEvent.create("realm-2")));

        Map<String, String> expected = new HashMap<>();
        expected.put("user-1", "realm-1");
        expected.put("user-2", "realm-1");
        expected.put("key-1", null);
        assertEquals(expected, invalidations.users);
        assertEquals(Set.of("realm-2"), invalidations.realms);
    }

    @Test
    void clearingTheUserCacheCoversAllRealms() {
        UserInvalidations invalidations = UserInvalidations.of(UserInvalidations.USER_CLEAR_CACHE_EVENTS, List.of(ClearCacheEvent.getInstance()));
        assertEquals(Set.of(UserInvalidations.ALL_REALMS), invalidations.realms);
        assertTrue(invalidations.users.isEmpty());
    }

    @Test
    void otherTaskKeysAreIgnored() {
        assertTrue(UserInvalidations.of("REALM_INVALIDATION_EVENTS", List.of(new CacheKeyInvalidatedEvent("realm-1"))).isEmpty());
    }
}
