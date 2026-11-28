// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Readiness;
import org.keycloak.switchyard.proxy.state.StateStore;

/**
 * Ready once the proxy knows the capture state: from its state file, or, without one, once each cluster has answered or failed its first capture report (R-PRX-100).
 * It is not ready before the state file is read.
 */
@Readiness
@ApplicationScoped
public class CaptureReadiness implements HealthCheck {

    @Inject
    StateStore states;

    @Inject
    CaptureMonitor captures;

    @Override
    public HealthCheckResponse call() {
        StateStore.State state = states.current();
        // TODO require the first round of capture reports also with a state file, so the capture's readiness no longer reads the state
        boolean ready = state != null && (state.capture() != null || captures.firstRoundDone());
        return HealthCheckResponse.named("first capture reports in").status(ready).build();
    }
}
