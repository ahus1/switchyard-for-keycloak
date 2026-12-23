// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.events;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import org.jboss.logging.Logger;
import org.keycloak.events.Event;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.events.admin.AuthDetails;
import org.keycloak.models.KeycloakSession;
import org.keycloak.switchyard.common.StoredAdminEvent;
import org.keycloak.switchyard.common.StoredEvent;
import org.keycloak.switchyard.spi.EventTypes;
import org.keycloak.switchyard.spi.capture.WriterCapture;

/**
 * Seals an event that the store has written as an obligation of the transaction that wrote it (R-SPI-53); a capture failure never fails the write.
 */
public final class StoredEvents {

    private static final Logger LOG = Logger.getLogger(StoredEvents.class);

    private final KeycloakSession session;
    private final WriterCapture writer;

    StoredEvents(KeycloakSession session, WriterCapture writer) {
        this.session = session;
        this.writer = writer;
    }

    void written(Event event) {
        try {
            if (storing(event.getRealmId()) && event.getType() != null) {
                writer.sealed(session, event.getRealmId(), stored(event));
            }
        } catch (RuntimeException e) {
            LOG.errorf(e, "Could not capture the stored event %s; fix the cause and resync the affected event", event.getId());
        }
    }

    void written(AdminEvent event, boolean includeRepresentation) {
        try {
            if (storing(event.getRealmId()) && event.getOperationType() != null) {
                writer.sealed(session, event.getRealmId(), stored(event, includeRepresentation));
            }
        } catch (RuntimeException e) {
            LOG.errorf(e, "Could not capture the stored admin event %s; fix the cause and resync the affected event", event.getId());
        }
    }

    /** The event as the store wrote it (R-SPI-53). */
    public static StoredEvent stored(Event event) {
        return new StoredEvent(new StoredEvent.Event(event.getId(), event.getTime(), EventTypes.name(event.getType()), event.getRealmId(), event.getClientId(),
                event.getUserId(), event.getSessionId(), event.getIpAddress(), event.getError(), copy(event.getDetails())));
    }

    /** The admin event as the store wrote it, with the representation only if the store kept it (R-SPI-53). */
    public static StoredAdminEvent stored(AdminEvent event, boolean includeRepresentation) {
        AuthDetails auth = event.getAuthDetails();
        return new StoredAdminEvent(new StoredAdminEvent.Event(event.getId(), event.getTime(), event.getRealmId(),
                auth == null ? null : new StoredAdminEvent.AuthDetails(auth.getRealmId(), auth.getClientId(), auth.getUserId(), auth.getIpAddress()),
                event.getOperationType().toString(), event.getResourceTypeAsString(), event.getResourcePath(),
                includeRepresentation ? event.getRepresentation() : null, event.getError(), copy(event.getDetails())));
    }

    private static Map<String, String> copy(Map<String, String> notes) {
        // PAR records can carry notes without a value, which Map.copyOf rejects.
        return notes == null || notes.isEmpty() ? null : Collections.unmodifiableMap(new LinkedHashMap<>(notes));
    }

    private boolean storing(String realmId) {
        return realmId != null && session.getTransactionManager().isActive();
    }
}
