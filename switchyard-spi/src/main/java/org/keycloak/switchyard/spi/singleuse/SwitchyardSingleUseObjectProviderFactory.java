// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.singleuse;

import org.keycloak.Config;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.SingleUseObjectProvider;
import org.keycloak.models.SingleUseObjectProviderFactory;
import org.keycloak.provider.ProviderFactory;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.Wrapping;

/**
 * Wraps the single-use object provider that Keycloak would otherwise select (D-39, R-SPI-35).
 */
public final class SwitchyardSingleUseObjectProviderFactory implements SingleUseObjectProviderFactory<SwitchyardSingleUseObjectProvider> {

    private volatile String delegateId;

    @Override
    public SwitchyardSingleUseObjectProvider create(KeycloakSession session) {
        return new SwitchyardSingleUseObjectProvider(session.getProvider(SingleUseObjectProvider.class, delegateId(session.getKeycloakSessionFactory())));
    }

    // another factory's postInit may create a provider before this factory's postInit has run
    private String delegateId(KeycloakSessionFactory factory) {
        String id = delegateId;
        if (id == null) {
            id = Wrapping.delegate(factory, SingleUseObjectProvider.class, this).map(ProviderFactory::getId)
                    .orElseThrow(() -> new IllegalStateException("No single-use object provider to wrap"));
            delegateId = id;
        }
        return id;
    }

    @Override
    public void init(Config.Scope config) {
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
        Wrapping.init(factory, SingleUseObjectProvider.class, this).ifPresent(delegate -> delegateId = delegate.getId());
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
