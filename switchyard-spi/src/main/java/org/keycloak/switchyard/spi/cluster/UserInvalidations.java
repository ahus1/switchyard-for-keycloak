// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.cluster;

import java.lang.reflect.Field;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import org.keycloak.cluster.ClusterEvent;

/**
 * Reads the users and realms that the user cache's invalidations name (R-SPI-37, R-SPI-39).
 * The event classes belong to Keycloak's Infinispan module, and one exists only from 26.8, so they are matched by name.
 */
final class UserInvalidations {

    static final String USER_INVALIDATION_EVENTS = "USER_INVALIDATION_EVENTS";
    static final String USER_CLEAR_CACHE_EVENTS = "USER_CLEAR_CACHE_EVENTS";
    static final String ALL_REALMS = "all realms";

    private static final Set<String> USER_EVENTS = Set.of("UserUpdatedEvent", "UserFullInvalidationEvent", "UserConsentsUpdatedEvent",
            "UserFederationLinkUpdatedEvent", "UserFederationLinkRemovedEvent", "UserVerifiableCredentialsUpdatedEvent");
    // its ID is a cache key, which names a user only if a user with that ID exists
    private static final String CACHE_KEY_EVENT = "CacheKeyInvalidatedEvent";
    private static final String REALM_EVENT = "UserCacheRealmInvalidationEvent";

    /** The users by ID, each with the realm ID where the event carries one, else {@code null}. */
    final Map<String, String> users = new LinkedHashMap<>();
    /** The realm IDs whose users were all invalidated, or {@link #ALL_REALMS}. */
    final Set<String> realms = new LinkedHashSet<>();

    static UserInvalidations of(String taskKey, Collection<? extends ClusterEvent> events) {
        UserInvalidations result = new UserInvalidations();
        if (USER_CLEAR_CACHE_EVENTS.equals(taskKey)) {
            result.realms.add(ALL_REALMS);
        } else if (USER_INVALIDATION_EVENTS.equals(taskKey)) {
            events.forEach(result::add);
        }
        return result;
    }

    boolean isEmpty() {
        return users.isEmpty() && realms.isEmpty();
    }

    private void add(ClusterEvent event) {
        String name = event.getClass().getSimpleName();
        if (USER_EVENTS.contains(name) || CACHE_KEY_EVENT.equals(name)) {
            String id = string(event, "id");
            if (id != null) {
                String realmId = string(event, "realmId");
                if (realmId != null || !users.containsKey(id)) {
                    users.put(id, realmId);
                }
            }
        } else if (REALM_EVENT.equals(name)) {
            String realmId = string(event, "id");
            if (realmId != null) {
                realms.add(realmId);
            }
        }
    }

    // the fields are not public, and only some events have a getter
    private static String string(Object event, String fieldName) {
        for (Class<?> type = event.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(fieldName);
                field.setAccessible(true);
                return field.get(event) instanceof String value ? value : null;
            } catch (NoSuchFieldException e) {
                // look in the superclass
            } catch (ReflectiveOperationException | RuntimeException e) {
                return null;
            }
        }
        return null;
    }
}
