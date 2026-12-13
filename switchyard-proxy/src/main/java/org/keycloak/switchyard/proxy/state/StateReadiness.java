// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Readiness;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;

/**
 * Ready once the controller has read its state and decided its initial freeze, or the proxy has applied its first controller configuration (R-PRX-49, R-PRX-100).
 * The controller can finish deciding its freeze even when a cluster is unavailable.
 * SmallRye Health is ready only when each readiness check is, and on shutdown it adds its own check that turns the readiness down during the shutdown delay (R-PRX-50).
 */
@Readiness
@ApplicationScoped
public class StateReadiness implements HealthCheck {

    @Inject
    SwitchyardConfig config;

    @Inject
    Instance<StateStore> states;

    @Inject
    Instance<ControllerClient> client;

    @Override
    public HealthCheckResponse call() {
        return switch (config.role()) {
            case CONTROLLER -> {
                StateStore.State state = states.get().current();
                yield HealthCheckResponse.named("controller state ready").status(state != null && state.captureDecided()).build();
            }
            case PROXY -> HealthCheckResponse.named("controller configuration applied").status(client.get().ready()).build();
        };
    }
}
