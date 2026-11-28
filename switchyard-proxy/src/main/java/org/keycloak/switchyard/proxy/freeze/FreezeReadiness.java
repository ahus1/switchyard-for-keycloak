// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.freeze;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Readiness;
import org.keycloak.switchyard.proxy.state.StateStore;

/**
 * Ready once the freeze knows whether to refuse writes: from the capture state in the state file, or, without one, once each cluster has
 * answered or failed its first capture report (R-PRX-100, D-295).
 * It is not ready before the state file is read.
 */
@Readiness
@ApplicationScoped
public class FreezeReadiness implements HealthCheck {

    @Inject
    StateStore states;

    @Override
    public HealthCheckResponse call() {
        StateStore.State state = states.current();
        boolean ready = state != null && state.captureDecided();
        return HealthCheckResponse.named("write freeze decided").status(ready).build();
    }
}
