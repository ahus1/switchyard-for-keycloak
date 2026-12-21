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
import org.keycloak.switchyard.spi.capture.Dispatcher;

/**
 * Registers the apply and capture endpoints under {@code /realms/{realm}/switchyard} (R-CFG-6).
 * It reads the configuration of the event listener, so the options are set once.
 */
public final class SwitchyardRealmResourceProviderFactory implements RealmResourceProviderFactory {

    private Optional<SwitchyardConfig> config = Optional.empty();
    private Optional<Dispatcher> dispatcher = Optional.empty();

    @Override
    public RealmResourceProvider create(KeycloakSession session) {
        return new ApplyResource(session, config, dispatcher);
    }

    /** The endpoints with the staged receipts of T-417, for the test-only provider that selects them until T-432 does in production. */
    public static RealmResourceProvider withReceipts(KeycloakSession session, Optional<SwitchyardConfig> config, Optional<Dispatcher> dispatcher) {
        return new ApplyResource(session, config, dispatcher, ReceiptGate.INSTANCE);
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
        return Switchyard.PROVIDER_ID;
    }
}
