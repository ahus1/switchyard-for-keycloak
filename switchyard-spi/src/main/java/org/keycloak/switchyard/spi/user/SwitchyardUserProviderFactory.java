// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.user;

import org.jboss.logging.Logger;
import org.keycloak.Config;
import org.keycloak.connections.jpa.JpaConnectionProvider;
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
 * Wraps the user provider that Keycloak would otherwise select in a dynamic proxy that records its user writes (R-SPI-47, R-SPI-56, D-89, D-109).
 */
public final class SwitchyardUserProviderFactory implements UserProviderFactory<UserProvider> {

    private static final Logger LOG = Logger.getLogger(SwitchyardUserProviderFactory.class);

    private volatile String delegateId;
    private volatile boolean checked;

    @Override
    public UserProvider create(KeycloakSession session) {
        KeycloakSessionFactory factory = session.getKeycloakSessionFactory();
        UserProvider delegate = session.getProvider(UserProvider.class, delegateId(factory));
        Dispatcher dispatcher = SwitchyardSingleUseObjectProviderFactory.dispatcher(factory);
        if (dispatcher == null) {
            return delegate;
        }
        checkMethods(delegate);
        return UserProviderProxy.wrap(delegate, (realm, userId, removed) -> CaptureContext.userWritten(session, dispatcher, realm, userId, removed),
                id -> VerifiableCredentials.get().issuedCredentialOwner(session.getProvider(JpaConnectionProvider.class).getEntityManager(), id, false));
    }

    // D-109: a new Keycloak version shows its new methods before a test misses them
    private void checkMethods(UserProvider delegate) {
        if (!checked) {
            checked = true;
            for (String method : UserProviderProxy.WRITES.unlisted(delegate.getClass())) {
                LOG.errorf("The user provider method %s is in none of Switchyard's lists, so Switchyard does not capture its writes; check the supported Keycloak versions and report it", method);
            }
        }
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
        VerifiableCredentials.get();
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
