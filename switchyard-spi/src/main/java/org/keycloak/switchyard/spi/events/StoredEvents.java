// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.events;

import org.jboss.logging.Logger;
import org.keycloak.events.Event;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.models.KeycloakSession;
import org.keycloak.switchyard.spi.capture.CaptureContext;
import org.keycloak.switchyard.spi.capture.Dispatcher;

/**
 * Hands an event that the store has written to the capture of the session that wrote it (R-SPI-53); a capture failure never fails the write.
 */
final class StoredEvents {

    private static final Logger LOG = Logger.getLogger(StoredEvents.class);

    private final KeycloakSession session;
    private final Dispatcher dispatcher;

    StoredEvents(KeycloakSession session, Dispatcher dispatcher) {
        this.session = session;
        this.dispatcher = dispatcher;
    }

    void written(Event event) {
        try {
            CaptureContext.eventStored(session, dispatcher, event);
        } catch (RuntimeException e) {
            LOG.errorf(e, "Could not capture the stored event %s; fix the cause and resync the affected event", event.getId());
        }
    }

    void written(AdminEvent event, boolean includeRepresentation) {
        try {
            CaptureContext.adminEventStored(session, dispatcher, event, includeRepresentation);
        } catch (RuntimeException e) {
            LOG.errorf(e, "Could not capture the stored admin event %s; fix the cause and resync the affected event", event.getId());
        }
    }
}
