// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.events;

import org.keycloak.events.Event;
import org.keycloak.events.EventQuery;
import org.keycloak.events.EventStoreProvider;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.events.admin.AdminEventQuery;
import org.keycloak.models.RealmModel;

/**
 * An event store other than Keycloak's JPA store, which captures each event after the delegate wrote it (D-92).
 */
final class DelegatingEventStoreProvider implements EventStoreProvider {

    private final EventStoreProvider delegate;
    private final StoredEvents capture;

    DelegatingEventStoreProvider(EventStoreProvider delegate, StoredEvents capture) {
        this.delegate = delegate;
        this.capture = capture;
    }

    @Override
    public void onEvent(Event event) {
        delegate.onEvent(event);
        capture.written(event);
    }

    @Override
    public void onEvent(AdminEvent event, boolean includeRepresentation) {
        delegate.onEvent(event, includeRepresentation);
        capture.written(event, includeRepresentation);
    }

    @Override
    public EventQuery createQuery() {
        return delegate.createQuery();
    }

    @Override
    public AdminEventQuery createAdminQuery() {
        return delegate.createAdminQuery();
    }

    // Keycloak still calls the deprecated methods, so the delegate must receive them
    @Override
    @SuppressWarnings("deprecation")
    public void clear() {
        delegate.clear();
    }

    @Override
    public void clear(RealmModel realm) {
        delegate.clear(realm);
    }

    @Override
    @SuppressWarnings("removal")
    public void clear(RealmModel realm, long olderThan) {
        delegate.clear(realm, olderThan);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void clearExpiredEvents() {
        delegate.clearExpiredEvents();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void clearAdmin() {
        delegate.clearAdmin();
    }

    @Override
    public void clearAdmin(RealmModel realm) {
        delegate.clearAdmin(realm);
    }

    @Override
    @SuppressWarnings("removal")
    public void clearAdmin(RealmModel realm, long olderThan) {
        delegate.clearAdmin(realm, olderThan);
    }

    // the session closes the delegate
    @Override
    public void close() {
    }
}
