// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.user;

import org.keycloak.Config;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.UserProvider;
import org.keycloak.models.UserProviderFactory;
import org.keycloak.provider.ProviderFactory;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.Wrapping;
import org.keycloak.switchyard.spi.capture.CaptureContext;
import org.keycloak.switchyard.spi.capture.Dispatcher;
import org.keycloak.switchyard.spi.singleuse.SwitchyardSingleUseObjectProviderFactory;

/**
 * Wraps the user provider that Keycloak would otherwise select in a dynamic proxy that records its stored credential writes (R-SPI-47, D-89).
 */
public final class SwitchyardUserProviderFactory implements UserProviderFactory<UserProvider> {

    private volatile String delegateId;

    @Override
    public UserProvider create(KeycloakSession session) {
        KeycloakSessionFactory factory = session.getKeycloakSessionFactory();
        UserProvider delegate = session.getProvider(UserProvider.class, delegateId(factory));
        Dispatcher dispatcher = SwitchyardSingleUseObjectProviderFactory.dispatcher(factory);
        if (dispatcher == null) {
            return delegate;
        }
        return UserProviderProxy.wrap(delegate, (realm, user) -> CaptureContext.credentialWritten(session, dispatcher, realm, user));
    }

    // another factory's postInit may create a provider before this factory's postInit has run
    private String delegateId(KeycloakSessionFactory factory) {
        String id = delegateId;
        if (id == null) {
            id = Wrapping.delegate(factory, UserProvider.class, this).map(ProviderFactory::getId)
                    .orElseThrow(() -> new IllegalStateException("No user provider to wrap"));
            delegateId = id;
        }
        return id;
    }

    @Override
    public void init(Config.Scope config) {
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
        Wrapping.init(factory, UserProvider.class, this).ifPresent(delegate -> delegateId = delegate.getId());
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
