// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.events;

import org.keycloak.Config;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.events.EventStoreProvider;
import org.keycloak.events.EventStoreProviderFactory;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.provider.ProviderFactory;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.Wrapping;
import org.keycloak.switchyard.spi.capture.Dispatcher;
import org.keycloak.switchyard.spi.singleuse.SwitchyardSingleUseObjectProviderFactory;

/**
 * Wraps the event store that Keycloak would otherwise select, so the events it writes are captured after the write (R-SPI-54, D-92).
 */
public final class SwitchyardEventStoreProviderFactory implements EventStoreProviderFactory {

    static final String JPA = "jpa";

    private volatile String delegateId;

    @Override
    public EventStoreProvider create(KeycloakSession session) {
        KeycloakSessionFactory factory = session.getKeycloakSessionFactory();
        String id = delegateId(factory);
        Dispatcher dispatcher = SwitchyardSingleUseObjectProviderFactory.dispatcher(factory);
        if (dispatcher == null) {
            return session.getProvider(EventStoreProvider.class, id);
        }
        StoredEvents capture = new StoredEvents(session, dispatcher);
        // JpaEventStoreProviderFactory.invalidate casts the session's store to its class to clear expired admin events (KF-14)
        if (JPA.equals(id)) {
            return new SwitchyardJpaEventStoreProvider(session, session.getProvider(JpaConnectionProvider.class).getEntityManager(), capture);
        }
        return new DelegatingEventStoreProvider(session.getProvider(EventStoreProvider.class, id), capture);
    }

    // another factory's postInit may create a provider before this factory's postInit has run
    private String delegateId(KeycloakSessionFactory factory) {
        String id = delegateId;
        if (id == null) {
            id = Wrapping.delegate(factory, EventStoreProvider.class, this).map(ProviderFactory::getId)
                    .orElseThrow(() -> new IllegalStateException("No event store to wrap"));
            delegateId = id;
        }
        return id;
    }

    @Override
    public void init(Config.Scope config) {
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
        Wrapping.init(factory, EventStoreProvider.class, this).ifPresent(delegate -> delegateId = delegate.getId());
    }

    @Override
    public void close() {
    }

    @Override
    public String getId() {
        return Switchyard.PROVIDER_ID;
    }

    @Override
    public int order() {
        return Wrapping.ORDER;
    }
}
