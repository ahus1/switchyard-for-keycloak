// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.freeze;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/** The counters of refused and unknown writes, which register a series with its first tag value (R-MET-15, R-MET-16, D-293). */
@ApplicationScoped
public class FreezeMetrics {

    static final String WRITES_REFUSED = "switchyard.writes.refused";
    static final String WRITES_UNKNOWN = "switchyard.writes.unknown";

    private final MeterRegistry registry;

    @Inject
    public FreezeMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /** Counts a refused write by the name of the rule that refused it, or the bounded key of an unknown write (R-MET-15, R-MET-16). */
    public void writeRefused(String rule) {
        Counter.builder(WRITES_REFUSED).tag("rule", rule).description("Writes refused during the freeze, by rule or by the key of an unknown write")
                .register(registry).increment();
    }

    /** Counts an unknown write forwarded while Switchyard sleeps, by its bounded key (R-MET-16). */
    public void writeUnknown(String key) {
        Counter.builder(WRITES_UNKNOWN).tag("key", key).description("Unknown writes forwarded while Switchyard sleeps, by key")
                .register(registry).increment();
    }
}
