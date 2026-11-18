// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.events;

import jakarta.persistence.EntityManager;
import org.keycloak.events.Event;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.events.jpa.JpaEventStoreProvider;
import org.keycloak.models.KeycloakSession;

/**
 * Keycloak's JPA event store, which captures each event after writing it (D-92); a subclass, so Keycloak's cast to its class still works.
 */
final class SwitchyardJpaEventStoreProvider extends JpaEventStoreProvider {

    private final StoredEvents capture;

    SwitchyardJpaEventStoreProvider(KeycloakSession session, EntityManager em, StoredEvents capture) {
        super(session, em);
        this.capture = capture;
    }

    @Override
    public void onEvent(Event event) {
        super.onEvent(event);
        capture.written(event);
    }

    @Override
    public void onEvent(AdminEvent event, boolean includeRepresentation) {
        super.onEvent(event, includeRepresentation);
        capture.written(event, includeRepresentation);
    }
}
