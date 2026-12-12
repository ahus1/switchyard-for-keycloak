// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.freeze;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Readiness;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.state.ControllerClient;
import org.keycloak.switchyard.proxy.state.StateStore;

/**
 * Ready once the freeze knows whether to refuse writes: from the capture state in the state file, or, without one, once each cluster has
 * answered or failed its first capture report (R-PRX-100, D-295).
 * It is not ready before the controller has read the state file; a proxy has it decided with the first configuration it applied.
 */
@Readiness
@ApplicationScoped
public class FreezeReadiness implements HealthCheck {

    @Inject
    SwitchyardConfig config;

    @Inject
    Instance<StateStore> states;

    @Inject
    Instance<ControllerClient> client;

    @Override
    public HealthCheckResponse call() {
        boolean ready;
        switch (config.role()) {
            case CONTROLLER -> {
                StateStore.State state = states.get().current();
                ready = state != null && state.captureDecided();
            }
            default -> ready = client.get().snapshot() != null;
        }
        return HealthCheckResponse.named("write freeze decided").status(ready).build();
    }
}
