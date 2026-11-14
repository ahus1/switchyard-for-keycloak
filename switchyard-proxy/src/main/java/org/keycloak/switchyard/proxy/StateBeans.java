// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import java.time.Clock;

/** Wires the single-instance state seams and the clock as CDI beans (C-12). */
@ApplicationScoped
class StateBeans {

    @Produces
    @ApplicationScoped
    Clock clock() {
        return Clock.systemUTC();
    }

    @Produces
    @ApplicationScoped
    Sequencer sequencer() {
        return new InMemorySequencer();
    }

    @Produces
    @ApplicationScoped
    SwitchyardEventStore eventStore(Sequencer sequencer, Clock clock) {
        return new InMemoryEventStore(sequencer, clock);
    }

    @Produces
    @ApplicationScoped
    ModeStore modeStore(SwitchyardConfig config) {
        return new InMemoryModeStore(config.initialMode());
    }
}
