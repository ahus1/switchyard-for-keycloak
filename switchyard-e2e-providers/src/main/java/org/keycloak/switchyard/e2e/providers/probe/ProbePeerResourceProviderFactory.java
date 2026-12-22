// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e.providers.probe;

import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Response;
import org.keycloak.Config;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.provider.EnvironmentDependentProviderFactory;
import org.keycloak.services.resource.RealmResourceProvider;
import org.keycloak.services.resource.RealmResourceProviderFactory;

/** Registers {@code /realms/{realm}/switchyard-probe-peer/apply}, the {@link ProbePeer} that the staged direct delivery sends to (T-419). */
public final class ProbePeerResourceProviderFactory implements RealmResourceProviderFactory, EnvironmentDependentProviderFactory, RealmResourceProvider {

    @Override
    public boolean isSupported(Config.Scope scope) {
        return Probe.ACTIVE;
    }

    @Override
    public RealmResourceProvider create(KeycloakSession session) {
        return this;
    }

    @Override
    public Object getResource() {
        return this;
    }

    @POST
    @Path("apply")
    public Response apply(byte[] body) throws Exception {
        ProbePeer.receive(body);
        return Response.noContent().build();
    }

    @Override
    public void init(Config.Scope scope) {
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
    }

    @Override
    public void close() {
    }

    @Override
    public String getId() {
        return "switchyard-probe-peer";
    }
}
