// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Readiness;

/**
 * Ready once the proxy has read its state file; it says nothing about the clusters (R-PRX-49).
 * SmallRye Health is ready only when each readiness check is, and on shutdown it adds its own check that turns the readiness down during the shutdown delay (R-PRX-50).
 */
@Readiness
@ApplicationScoped
public class StateReadiness implements HealthCheck {

    @Inject
    StateStore states;

    @Override
    public HealthCheckResponse call() {
        return HealthCheckResponse.named("state read").status(states.current() != null).build();
    }
}
