// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.cluster;

import org.keycloak.Config;
import org.keycloak.cluster.ClusterProvider;
import org.keycloak.cluster.ClusterProviderFactory;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.provider.ProviderFactory;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.Wrapping;
import org.keycloak.switchyard.spi.singleuse.SwitchyardSingleUseObjectProviderFactory;

/**
 * Wraps the cluster provider that Keycloak would otherwise select (D-39, R-SPI-38): embedded or remote Infinispan, or
 * with the {@code stateless} feature {@code infinispan-db}.
 */
public final class SwitchyardClusterProviderFactory implements ClusterProviderFactory {

    private volatile String delegateId;

    @Override
    public ClusterProvider create(KeycloakSession session) {
        KeycloakSessionFactory factory = session.getKeycloakSessionFactory();
        return new SwitchyardClusterProvider(session, session.getProvider(ClusterProvider.class, delegateId(factory)),
                SwitchyardSingleUseObjectProviderFactory.dispatcher(factory));
    }

    // another factory's postInit may create a provider before this factory's postInit has run
    private String delegateId(KeycloakSessionFactory factory) {
        String id = delegateId;
        if (id == null) {
            id = Wrapping.delegate(factory, ClusterProvider.class, this).map(ProviderFactory::getId)
                    .orElseThrow(() -> new IllegalStateException("No cluster provider to wrap"));
            delegateId = id;
        }
        return id;
    }

    @Override
    public void init(Config.Scope config) {
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
        Wrapping.init(factory, ClusterProvider.class, this).ifPresent(delegate -> delegateId = delegate.getId());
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
