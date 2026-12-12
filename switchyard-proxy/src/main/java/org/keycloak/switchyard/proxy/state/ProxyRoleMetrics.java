// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.keycloak.switchyard.proxy.common.Mode;

/**
 * What a public proxy reports about itself on its own management port (feature 027, R-MET-34, R-MET-35): the mode and freeze it last applied, its version
 * and whether it reaches the controller.
 * It reads only the proxy's local snapshot, so it keeps answering while the controller is unreachable and never carries the controller's queue.
 * The proxy role registers it once it starts (T-339); no tag holds an identity.
 */
public final class ProxyRoleMetrics {

    static final String APPLIED_MODE = "switchyard.proxy.applied.mode";
    static final String APPLIED_FROZEN = "switchyard.proxy.applied.frozen";
    static final String APPLIED_VERSION = "switchyard.proxy.applied.version";
    static final String CONNECTED = "switchyard.proxy.controller.connected";
    static final String ISOLATED = "switchyard.proxy.isolated";

    private ProxyRoleMetrics() {
    }

    /**
     * @param snapshot  the applied snapshot, or {@code null} until the first configuration was applied
     * @param connected whether the latest poll succeeded
     * @param isolated  whether an established proxy lost contact and serves its last snapshot
     */
    public static void register(MeterRegistry registry, Supplier<ProxySnapshot> snapshot, BooleanSupplier connected, BooleanSupplier isolated) {
        for (Mode mode : Mode.values()) {
            Gauge.builder(APPLIED_MODE, () -> {
                ProxySnapshot s = snapshot.get();
                return s != null && s.mode() == mode ? 1 : 0;
            }).tag("state", mode.name()).description("1 for the mode the proxy last applied, 0 for the others, all 0 until it applied a configuration").register(registry);
        }
        Gauge.builder(APPLIED_FROZEN, () -> {
            ProxySnapshot s = snapshot.get();
            return s != null && s.frozen() ? 1 : 0;
        }).description("1 while the freeze the proxy last applied refuses writes, 0 otherwise").register(registry);
        Gauge.builder(APPLIED_VERSION, () -> {
            ProxySnapshot s = snapshot.get();
            return s == null ? 0 : s.version();
        }).description("The desired-state version the proxy last applied, 0 until it applied one").register(registry);
        Gauge.builder(CONNECTED, () -> connected.getAsBoolean() ? 1 : 0)
                .description("1 while the proxy's latest poll of the controller succeeded").register(registry);
        Gauge.builder(ISOLATED, () -> isolated.getAsBoolean() ? 1 : 0)
                .description("1 while an established proxy has lost contact with the controller and serves its last applied state").register(registry);
    }
}
