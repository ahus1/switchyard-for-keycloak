// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Readiness;

/**
 * Ready once the proxy has read its state file and serves public traffic; it says nothing about the clusters (R-PRX-49).
 * On shutdown, SmallRye Health adds its own check that turns the readiness down during the shutdown delay (R-PRX-50).
 */
@Readiness
@ApplicationScoped
public class ProxyReadiness implements HealthCheck {

    @Inject
    StateStore states;

    @Inject
    PublicRoutes routes;

    @Override
    public HealthCheckResponse call() {
        boolean ready = states.current() != null && routes.serving();
        return HealthCheckResponse.named("state file read and public routes serving").status(ready).build();
    }
}
