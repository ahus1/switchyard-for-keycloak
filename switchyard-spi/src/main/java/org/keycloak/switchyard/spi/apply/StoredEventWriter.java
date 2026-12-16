// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import io.opentelemetry.api.trace.Span;
import org.jboss.logging.Logger;
import org.keycloak.events.Event;
import org.keycloak.events.EventStoreProvider;
import org.keycloak.events.EventType;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.events.admin.AuthDetails;
import org.keycloak.events.admin.OperationType;
import org.keycloak.models.KeycloakSession;
import org.keycloak.switchyard.common.StoredAdminEvent;
import org.keycloak.switchyard.common.StoredEvent;
import org.keycloak.switchyard.spi.EventTypes;
import org.keycloak.switchyard.spi.SwitchyardMetrics;

/**
 * Writes stored events to the target's event store directly, so the realm's event settings do not filter them and no listener runs
 * (R-APL-10, R-APL-19, D-93).
 */
final class StoredEventWriter {

    private static final Logger LOG = Logger.getLogger(StoredEventWriter.class);
    static final String SKIPPED_ATTRIBUTE = "switchyard.skipped_events";

    private final KeycloakSession session;
    private final String sourceVersion;
    private final SwitchyardMetrics metrics;
    private long skipped;

    StoredEventWriter(KeycloakSession session, String sourceVersion, SwitchyardMetrics metrics) {
        this.session = session;
        this.sourceVersion = sourceVersion;
        this.metrics = metrics;
    }

    void write(StoredEvent item) {
        StoredEvent.Event stored = item.event();
        EventType type = EventTypes.find(stored.type());
        if (type == null) {
            skip("user", stored.id(), stored.type());
            return;
        }
        EventStoreProvider store = session.getProvider(EventStoreProvider.class);
        // R-APL-20: the time index keeps the lookup cheap, and a second insert would fail the batch on the primary key
        if (store.createQuery().realm(stored.realmId()).fromDate(stored.time()).toDate(stored.time()).getResultStream()
                .anyMatch(existing -> stored.id().equals(existing.getId()))) {
            return;
        }
        Event event = new Event();
        event.setId(stored.id());
        event.setTime(stored.time());
        event.setType(type);
        event.setRealmId(stored.realmId());
        event.setClientId(stored.clientId());
        event.setUserId(stored.userId());
        event.setSessionId(stored.sessionId());
        event.setIpAddress(stored.ipAddress());
        event.setError(stored.error());
        event.setDetails(stored.details());
        store.onEvent(event);
    }

    void write(StoredAdminEvent item) {
        StoredAdminEvent.Event stored = item.event();
        OperationType operation = valueOf(OperationType.class, stored.operationType());
        if (operation == null) {
            skip("admin", stored.id(), stored.operationType());
            return;
        }
        EventStoreProvider store = session.getProvider(EventStoreProvider.class);
        if (store.createAdminQuery().realm(stored.realmId()).fromTime(stored.time()).toTime(stored.time()).getResultStream()
                .anyMatch(existing -> stored.id().equals(existing.getId()))) {
            return;
        }
        AdminEvent event = new AdminEvent();
        event.setId(stored.id());
        event.setTime(stored.time());
        event.setRealmId(stored.realmId());
        if (stored.authDetails() != null) {
            AuthDetails auth = new AuthDetails();
            auth.setRealmId(stored.authDetails().realmId());
            auth.setClientId(stored.authDetails().clientId());
            auth.setUserId(stored.authDetails().userId());
            auth.setIpAddress(stored.authDetails().ipAddress());
            event.setAuthDetails(auth);
        }
        event.setOperationType(operation);
        event.setResourceTypeAsString(stored.resourceType());
        event.setResourcePath(stored.resourcePath());
        event.setRepresentation(stored.representation());
        event.setError(stored.error());
        event.setDetails(stored.details());
        store.onEvent(event, stored.representation() != null);
    }

    // R-APL-21, D-94: a type of a newer source; R-CFG-4: the line names no details, IP addresses or representation
    private void skip(String kind, String id, String type) {
        LOG.warnf("Skipped the stored %s event %s of the unknown type %s from Keycloak %s", kind, id, type, sourceVersion);
        metrics.skippedEvent(kind);
        Span.current().setAttribute(SKIPPED_ATTRIBUTE, ++skipped);
    }

    private static <E extends Enum<E>> E valueOf(Class<E> type, String name) {
        try {
            return name == null ? null : Enum.valueOf(type, name);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
