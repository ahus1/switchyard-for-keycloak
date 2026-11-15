// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import java.util.Optional;

import org.keycloak.Config;
import org.keycloak.events.Event;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.events.EventListenerProviderFactory;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.switchyard.spi.capture.CaptureContext;
import org.keycloak.switchyard.spi.capture.Dispatcher;
import org.keycloak.switchyard.spi.spike.SpikeProbe;

/**
 * The {@code switchyard} event listener, global for all realms; it also holds the configuration that the apply endpoint uses (R-CFG-3, R-CFG-6).
 */
public final class SwitchyardEventListenerProviderFactory implements EventListenerProviderFactory {

    private Optional<SwitchyardConfig> config = Optional.empty();
    private Dispatcher dispatcher;

    @Override
    public void init(Config.Scope scope) {
        config = SwitchyardConfig.read(scope);
        dispatcher = config.map(Dispatcher::new).orElse(null);
    }

    public Optional<SwitchyardConfig> config() {
        return config;
    }

    /** The node's dispatcher, which the resync endpoint shares for its user locks (R-RSY-2); empty without a configuration. */
    public Optional<Dispatcher> dispatcher() {
        return Optional.ofNullable(dispatcher);
    }

    @Override
    public EventListenerProvider create(KeycloakSession session) {
        return new EventListenerProvider() {
            @Override
            public void onEvent(Event event) {
                SpikeProbe.onEvent(session, event);
                // Without a complete configuration, capture nothing (R-SPI-16).
                if (dispatcher != null) {
                    CaptureContext.record(session, dispatcher, event);
                }
            }

            @Override
            public void onEvent(AdminEvent event, boolean includeRepresentation) {
                if (dispatcher != null) {
                    CaptureContext.record(session, dispatcher, event);
                }
            }

            @Override
            public void close() {
                SpikeProbe.onClose(session);
            }
        };
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
        if (dispatcher != null) {
            factory.register(event -> CaptureContext.record(dispatcher, event));
        }
    }

    // D-27: Keycloak sends every realm's user and admin events to a global listener, as the model events of D-20
    @Override
    public boolean isGlobal() {
        return true;
    }

    @Override
    public void close() {
    }

    @Override
    public String getId() {
        return Switchyard.PROVIDER_ID;
    }
}
