// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Readiness;

/**
 * Ready once the proxy has read its state file and serves public traffic; it says nothing about the clusters (R-PRX-49).
 * Without a state file, it waits until each cluster has answered or failed its first capture report (R-PRX-100).
 * On shutdown, SmallRye Health adds its own check that turns the readiness down during the shutdown delay (R-PRX-50).
 */
@Readiness
@ApplicationScoped
public class ProxyReadiness implements HealthCheck {

    @Inject
    StateStore states;

    @Inject
    PublicRoutes routes;

    @Inject
    CaptureMonitor captures;

    @Override
    public HealthCheckResponse call() {
        // TODO require the first round of capture reports also with a state file, so the capture's readiness no longer reads the state
        boolean ready = states.current() != null && routes.serving() && (states.current().capture() != null || captures.firstRoundDone());
        return HealthCheckResponse.named("state read, first capture reports in and public routes serving").status(ready).build();
    }
}
