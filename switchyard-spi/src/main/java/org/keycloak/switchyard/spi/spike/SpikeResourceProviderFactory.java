// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.spike;

import org.keycloak.Config;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.services.resource.RealmResourceProvider;
import org.keycloak.services.resource.RealmResourceProviderFactory;

/**
 * Temporary endpoint for the session start time spike (T-3); removed in T-6.
 * It is only active when the environment variable {@code SWITCHYARD_SPIKE_SECRET} is set.
 */
public final class SpikeResourceProviderFactory implements RealmResourceProviderFactory {

    @Override
    public RealmResourceProvider create(KeycloakSession session) {
        return new SpikeResource(session, System.getenv("SWITCHYARD_SPIKE_SECRET"));
    }

    @Override
    public void init(Config.Scope config) {
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
    }

    @Override
    public void close() {
    }

    @Override
    public String getId() {
        return "switchyard-spike";
    }
}
