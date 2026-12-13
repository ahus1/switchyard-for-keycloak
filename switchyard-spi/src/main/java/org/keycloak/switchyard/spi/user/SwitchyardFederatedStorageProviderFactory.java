// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.user;

import org.jboss.logging.Logger;
import org.keycloak.Config;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.provider.ProviderFactory;
import org.keycloak.storage.federated.UserFederatedStorageProvider;
import org.keycloak.storage.federated.UserFederatedStorageProviderFactory;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.Wrapping;
import org.keycloak.switchyard.spi.capture.CaptureContext;
import org.keycloak.switchyard.spi.capture.Dispatcher;
import org.keycloak.switchyard.spi.singleuse.SwitchyardSingleUseObjectProviderFactory;

/**
 * Wraps the federated storage that Keycloak would otherwise select in a dynamic proxy that records its user writes
 * (R-SPI-60, D-109, D-111); the capture joins the session that makes the call, also one of {@code runJobInTransaction} (A-47).
 */
public final class SwitchyardFederatedStorageProviderFactory implements UserFederatedStorageProviderFactory {

    private static final Logger LOG = Logger.getLogger(SwitchyardFederatedStorageProviderFactory.class);

    private volatile String delegateId;
    private volatile boolean checked;

    @Override
    public UserFederatedStorageProvider create(KeycloakSession session) {
        KeycloakSessionFactory factory = session.getKeycloakSessionFactory();
        UserFederatedStorageProvider delegate = session.getProvider(UserFederatedStorageProvider.class, delegateId(factory));
        Dispatcher dispatcher = SwitchyardSingleUseObjectProviderFactory.dispatcher(factory);
        if (dispatcher == null || delegate == null) {
            return delegate;
        }
        checkMethods(delegate);
        return FederatedStorageProxy.wrap(delegate, (realm, userId, removed) -> CaptureContext.userWritten(session, dispatcher, realm, userId, removed),
                id -> VerifiableCredentials.get().issuedCredentialOwner(session.getProvider(JpaConnectionProvider.class).getEntityManager(), id, true));
    }

    // D-109: a new Keycloak version shows its new methods before a test misses them
    private void checkMethods(UserFederatedStorageProvider delegate) {
        if (!checked) {
            checked = true;
            for (String method : FederatedStorageProxy.WRITES.unlisted(delegate.getClass())) {
                LOG.errorf("The federated storage method %s is in none of Switchyard's lists, so Switchyard does not capture its writes; check the supported Keycloak versions and report it", method);
            }
        }
    }

    // another factory's postInit may create a provider before this factory's postInit has run
    private String delegateId(KeycloakSessionFactory factory) {
        String id = delegateId;
        if (id == null) {
            id = Wrapping.delegate(factory, UserFederatedStorageProvider.class, this).map(ProviderFactory::getId)
                    .orElseThrow(() -> new IllegalStateException("No federated storage to wrap"));
            delegateId = id;
        }
        return id;
    }

    @Override
    public void init(Config.Scope config) {
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
        Wrapping.init(factory, UserFederatedStorageProvider.class, this).ifPresent(delegate -> delegateId = delegate.getId());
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
