// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Clock;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.proxy.common.Mode;

class StateMetricsTest {

    private final MeterRegistry registry = new SimpleMeterRegistry();
    private final InMemoryStateStore states = new InMemoryStateStore(Mode.BLUE, Clock.systemUTC());

    @BeforeEach
    void register() {
        new StateMetrics(registry, states);
    }

    private double value(String name, String... tags) {
        return registry.get(name).tags(tags).gauge().value();
    }

    @Test
    void modeIsOneForTheCurrentModeOnly() {
        assertEquals(1, value("switchyard.mode", "state", "BLUE"));
        assertEquals(0, value("switchyard.mode", "state", "GREEN"));
        states.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test");
        assertEquals(0, value("switchyard.mode", "state", "BLUE"));
        assertEquals(1, value("switchyard.mode", "state", "DRAINING_TO_GREEN"));
        states.compareAndSet(Mode.DRAINING_TO_GREEN, Mode.GREEN, "test");
        assertEquals(1, value("switchyard.mode", "state", "GREEN"));
        assertEquals(0, value("switchyard.mode", "state", "DRAINING_TO_GREEN"));
        assertEquals(0, value("switchyard.mode", "state", "DRAINING_TO_BLUE"));
    }

    @Test
    void desiredCaptureIsZeroForBothWhileUnknown() {
        if (states.current().capture() == null) {
            assertEquals(0, value("switchyard.capture.desired", "state", "RECORDING"));
            assertEquals(0, value("switchyard.capture.desired", "state", "SLEEPING"));
        }
        states.setCapture(CaptureState.RECORDING, "test");
        assertEquals(1, value("switchyard.capture.desired", "state", "RECORDING"));
        assertEquals(0, value("switchyard.capture.desired", "state", "SLEEPING"));
        states.setCapture(CaptureState.SLEEPING, "test");
        assertEquals(0, value("switchyard.capture.desired", "state", "RECORDING"));
        assertEquals(1, value("switchyard.capture.desired", "state", "SLEEPING"));
    }
}
