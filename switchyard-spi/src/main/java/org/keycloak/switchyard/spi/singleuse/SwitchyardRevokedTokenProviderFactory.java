// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.singleuse;

import org.keycloak.Config;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.RevokedTokenProvider;
import org.keycloak.models.RevokedTokenProviderFactory;
import org.keycloak.provider.ProviderFactory;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.Wrapping;

/**
 * Wraps the revoked-token provider that Keycloak would otherwise select (D-39, R-SPI-41).
 * <p>
 * The SPI compiles against stub copies of the interfaces, which exist only from Keycloak 26.7 (D-41); on older versions
 * no SPI declares this factory, so Keycloak never loads it.
 */
public final class SwitchyardRevokedTokenProviderFactory implements RevokedTokenProviderFactory<SwitchyardRevokedTokenProvider> {

    private volatile String delegateId;

    @Override
    public SwitchyardRevokedTokenProvider create(KeycloakSession session) {
        KeycloakSessionFactory factory = session.getKeycloakSessionFactory();
        return new SwitchyardRevokedTokenProvider(session, session.getProvider(RevokedTokenProvider.class, delegateId(factory)),
                SwitchyardSingleUseObjectProviderFactory.dispatcher(factory));
    }

    // another factory's postInit may create a provider before this factory's postInit has run
    private String delegateId(KeycloakSessionFactory factory) {
        String id = delegateId;
        if (id == null) {
            id = Wrapping.delegate(factory, RevokedTokenProvider.class, this).map(ProviderFactory::getId)
                    .orElseThrow(() -> new IllegalStateException("No revoked-token provider to wrap"));
            delegateId = id;
        }
        return id;
    }

    @Override
    public void init(Config.Scope config) {
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
        Wrapping.init(factory, RevokedTokenProvider.class, this).ifPresent(delegate -> delegateId = delegate.getId());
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
