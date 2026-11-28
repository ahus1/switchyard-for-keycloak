// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.runtime.Startup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.proxy.common.Mode;

/** The gauges of the proxy's mode and its desired capture state, registered at start (R-MET-14, D-293). */
@Startup
@ApplicationScoped
public class StateMetrics {

    static final String MODE = "switchyard.mode";
    static final String CAPTURE_DESIRED = "switchyard.capture.desired";

    @Inject
    public StateMetrics(MeterRegistry registry, StateStore states) {
        for (Mode mode : Mode.values()) {
            Gauge.builder(MODE, () -> states.current().mode() == mode ? 1 : 0).tag("state", mode.name())
                    .description("1 for the proxy's current mode, 0 for the others").register(registry);
        }
        for (CaptureState state : CaptureState.values()) {
            Gauge.builder(CAPTURE_DESIRED, () -> states.current().capture() == state ? 1 : 0).tag("state", state.name())
                    .description("1 for the capture state the proxy wants, 0 for the other, both 0 while it is unknown").register(registry);
        }
    }
}
