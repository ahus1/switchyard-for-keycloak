// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e.providers.probe;

import java.util.Optional;

import org.keycloak.Config;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.provider.EnvironmentDependentProviderFactory;
import org.keycloak.services.resource.RealmResourceProvider;
import org.keycloak.services.resource.RealmResourceProviderFactory;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.SwitchyardConfig;
import org.keycloak.switchyard.spi.SwitchyardEventListenerProviderFactory;
import org.keycloak.switchyard.spi.apply.SwitchyardRealmResourceProviderFactory;
import org.keycloak.switchyard.spi.capture.Dispatcher;

/**
 * Registers {@code /realms/{realm}/switchyard-staged}, the extension's endpoints with the staged receipts of T-417, in the probe's containers only,
 * until T-432 selects them in production.
 */
public final class StagedApplyResourceProviderFactory implements RealmResourceProviderFactory, EnvironmentDependentProviderFactory {

    private Optional<SwitchyardConfig> config = Optional.empty();
    private Optional<Dispatcher> dispatcher = Optional.empty();

    @Override
    public boolean isSupported(Config.Scope scope) {
        return Probe.ACTIVE;
    }

    @Override
    public RealmResourceProvider create(KeycloakSession session) {
        return SwitchyardRealmResourceProviderFactory.withReceipts(session, config, dispatcher);
    }

    @Override
    public void init(Config.Scope scope) {
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
        if (factory.getProviderFactory(EventListenerProvider.class, Switchyard.PROVIDER_ID) instanceof SwitchyardEventListenerProviderFactory listener) {
            config = listener.config();
            dispatcher = listener.dispatcher();
        }
    }

    @Override
    public void close() {
    }

    @Override
    public String getId() {
        return "switchyard-staged";
    }
}
