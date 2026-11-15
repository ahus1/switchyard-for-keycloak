// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import java.util.Optional;

import org.keycloak.Config;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.services.resource.RealmResourceProvider;
import org.keycloak.services.resource.RealmResourceProviderFactory;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.SwitchyardConfig;
import org.keycloak.switchyard.spi.SwitchyardEventListenerProviderFactory;

/**
 * Temporary endpoint {@code /realms/{realm}/switchyard-spike} for the offline session spike (T-20); T-25 removes it.
 */
public final class OfflineSpikeResourceProviderFactory implements RealmResourceProviderFactory {

    private Optional<SwitchyardConfig> config = Optional.empty();

    @Override
    public RealmResourceProvider create(KeycloakSession session) {
        return new OfflineSpikeResource(session, config);
    }

    @Override
    public void init(Config.Scope scope) {
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
        if (factory.getProviderFactory(EventListenerProvider.class, Switchyard.PROVIDER_ID) instanceof SwitchyardEventListenerProviderFactory listener) {
            config = listener.config();
        }
    }

    @Override
    public void close() {
    }

    @Override
    public String getId() {
        return "switchyard-spike";
    }
}
