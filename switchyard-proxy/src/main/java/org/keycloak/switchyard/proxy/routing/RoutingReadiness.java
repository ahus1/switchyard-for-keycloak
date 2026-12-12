// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Readiness;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.state.ControllerClient;

/** Ready once the proxy serves public traffic with a configuration from the controller, or the controller serves its routes; it says nothing about the clusters (R-PRX-49). */
@Readiness
@ApplicationScoped
public class RoutingReadiness implements HealthCheck {

    @Inject
    SwitchyardConfig config;

    @Inject
    Instance<PublicRoutes> routes;

    @Inject
    Instance<ControllerClient> client;

    @Override
    public HealthCheckResponse call() {
        return switch (config.role()) {
            case CONTROLLER -> HealthCheckResponse.named("controller routes serving").up().build();
            case PROXY -> HealthCheckResponse.named("public routes serving").status(routes.get().serving() && client.get().ready()).build();
        };
    }
}
