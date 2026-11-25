// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import java.util.Map;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;

/**
 * The extension's meters, created once for the fixed sets of their tags, so the hooks look up nothing by name;
 * without a registry, as while Keycloak's metrics are off, a no-op whose methods return at once (R-MET-19, D-215).
 */
public class SwitchyardMetrics {

    /** The no-op instance for a node with its metrics off. */
    public static final SwitchyardMetrics NONE = new SwitchyardMetrics();

    static final String APPLY_BATCHES = "switchyard.apply.batches";
    static final String SKIPPED_EVENTS = "switchyard.apply.skipped.events";
    static final String BUILD_INFO = "switchyard.build.info";

    private SwitchyardMetrics() {
    }

    /**
     * The meters in the registry, or {@link #NONE} if it is a composite without registries, as Micrometer's global
     * registry is while Keycloak's metrics are off; Keycloak adds its registry before the factories' {@code postInit}.
     */
    public static SwitchyardMetrics of(MeterRegistry registry) {
        if (registry instanceof CompositeMeterRegistry composite && composite.getRegistries().isEmpty()) {
            return NONE;
        }
        return new Active(registry);
    }

    /** Counts the answer to a batch: {@code 204} as {@code applied}, every other status as {@code rejected} (R-MET-8). */
    public void applied(int status) {
    }

    /** Counts a stored event of an unknown type, {@code user} or {@code admin} (R-APL-21). */
    public void skippedEvent(String kind) {
    }

    private static final class Active extends SwitchyardMetrics {

        private final Counter applied;
        private final Counter rejected;
        private final Map<String, Counter> skipped;

        Active(MeterRegistry registry) {
            Gauge.builder(BUILD_INFO, () -> 1).tag("version", Switchyard.VERSION)
                    .description("The version of the Switchyard extension").register(registry);
            applied = applyBatches(registry, "applied");
            rejected = applyBatches(registry, "rejected");
            skipped = Map.of("user", skippedEvents(registry, "user"), "admin", skippedEvents(registry, "admin"));
        }

        private static Counter applyBatches(MeterRegistry registry, String outcome) {
            return Counter.builder(APPLY_BATCHES).tag("outcome", outcome)
                    .description("Batches the proxy delivered to this node, by outcome").register(registry);
        }

        private static Counter skippedEvents(MeterRegistry registry, String kind) {
            return Counter.builder(SKIPPED_EVENTS).tag("kind", kind)
                    .description("Stored events of a type this Keycloak does not know, which the apply skipped").register(registry);
        }

        @Override
        public void applied(int status) {
            (status == 204 ? applied : rejected).increment();
        }

        @Override
        public void skippedEvent(String kind) {
            skipped.get(kind).increment();
        }
    }
}
