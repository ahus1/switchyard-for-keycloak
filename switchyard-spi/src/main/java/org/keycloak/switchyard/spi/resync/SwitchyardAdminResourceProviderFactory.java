// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.resync;

import java.util.Optional;

import org.keycloak.Config;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.RealmModel;
import org.keycloak.services.resources.admin.AdminEventBuilder;
import org.keycloak.services.resources.admin.ext.AdminRealmResourceProvider;
import org.keycloak.services.resources.admin.ext.AdminRealmResourceProviderFactory;
import org.keycloak.services.resources.admin.fgap.AdminPermissionEvaluator;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.SwitchyardConfig;
import org.keycloak.switchyard.spi.SwitchyardEventListenerProviderFactory;
import org.keycloak.switchyard.spi.capture.Dispatcher;

/**
 * Registers the resync endpoint under {@code /admin/realms/{realm}/switchyard} (R-RSY-1).
 * It shares the event listener's configuration and dispatcher, so resyncs and captured batches take the same user locks.
 */
public final class SwitchyardAdminResourceProviderFactory implements AdminRealmResourceProviderFactory, AdminRealmResourceProvider {

    private Optional<Dispatcher> dispatcher = Optional.empty();
    private int maxEntries = SwitchyardConfig.DEFAULT_RESYNC_MAX_ENTRIES;

    @Override
    public AdminRealmResourceProvider create(KeycloakSession session) {
        return this;
    }

    @Override
    public Object getResource(KeycloakSession session, RealmModel realm, AdminPermissionEvaluator auth, AdminEventBuilder adminEvent) {
        return new ResyncResource(session, realm, auth, dispatcher, maxEntries);
    }

    @Override
    public void init(Config.Scope scope) {
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
        if (factory.getProviderFactory(EventListenerProvider.class, Switchyard.PROVIDER_ID) instanceof SwitchyardEventListenerProviderFactory listener) {
            dispatcher = listener.dispatcher();
            maxEntries = listener.config().map(SwitchyardConfig::resyncMaxEntries).orElse(maxEntries);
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
