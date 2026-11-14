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

/**
 * The {@code switchyard} event listener; it also holds the configuration that the apply endpoint uses (R-CFG-3, R-CFG-6).
 */
public final class SwitchyardEventListenerProviderFactory implements EventListenerProviderFactory {

    private Optional<SwitchyardConfig> config = Optional.empty();

    @Override
    public void init(Config.Scope scope) {
        config = SwitchyardConfig.read(scope);
    }

    public Optional<SwitchyardConfig> config() {
        return config;
    }

    @Override
    public EventListenerProvider create(KeycloakSession session) {
        return new EventListenerProvider() {
            @Override
            public void onEvent(Event event) {
            }

            @Override
            public void onEvent(AdminEvent event, boolean includeRepresentation) {
            }

            @Override
            public void close() {
            }
        };
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
    }

    @Override
    public void close() {
    }

    @Override
    public String getId() {
        return Switchyard.PROVIDER_ID;
    }
}
