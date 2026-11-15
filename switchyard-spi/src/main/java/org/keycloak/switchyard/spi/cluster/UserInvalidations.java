// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.cluster;

import java.lang.reflect.Field;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.keycloak.cluster.ClusterEvent;

/**
 * Reads the users that the user cache's invalidations name (R-SPI-37).
 * Invalidations of all users of a realm or of all realms are ignored: they follow only a cache clear or a frozen structural change (D-57).
 * The event classes belong to Keycloak's Infinispan module, and one exists only from 26.8, so they are matched by name.
 */
final class UserInvalidations {

    static final String USER_INVALIDATION_EVENTS = "USER_INVALIDATION_EVENTS";

    private static final Set<String> USER_EVENTS = Set.of("UserUpdatedEvent", "UserFullInvalidationEvent", "UserConsentsUpdatedEvent",
            "UserFederationLinkUpdatedEvent", "UserFederationLinkRemovedEvent", "UserVerifiableCredentialsUpdatedEvent");
    // its ID is a cache key, which names a user only if a user with that ID exists
    private static final String CACHE_KEY_EVENT = "CacheKeyInvalidatedEvent";

    /** The users by ID, each with the realm ID where the event carries one, else {@code null}. */
    final Map<String, String> users = new LinkedHashMap<>();

    static UserInvalidations of(String taskKey, Collection<? extends ClusterEvent> events) {
        UserInvalidations result = new UserInvalidations();
        if (USER_INVALIDATION_EVENTS.equals(taskKey)) {
            events.forEach(result::add);
        }
        return result;
    }

    boolean isEmpty() {
        return users.isEmpty();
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
