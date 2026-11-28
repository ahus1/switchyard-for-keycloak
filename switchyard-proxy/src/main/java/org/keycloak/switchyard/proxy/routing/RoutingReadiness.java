// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Readiness;

/** Ready once the proxy serves public traffic; it says nothing about the clusters (R-PRX-49). */
@Readiness
@ApplicationScoped
public class RoutingReadiness implements HealthCheck {

    @Inject
    PublicRoutes routes;

    @Override
    public HealthCheckResponse call() {
        return HealthCheckResponse.named("public routes serving").status(routes.serving()).build();
    }
}
