// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * The controller's gauge of known proxies that lost contact (feature 027, R-MET-33), without a proxy identity tag: {@link ControllerStatus} names the proxies.
 * Losing contact does not mean a proxy stopped, and a closed or fenced member is not counted.
 * The controller role registers it once it starts (T-339).
 */
public final class ControllerMetrics {

    static final String DISCONNECTED = "switchyard.controller.proxies.disconnected";

    private ControllerMetrics() {
    }

    public static void register(MeterRegistry registry, ProxyMembership membership) {
        Gauge.builder(DISCONNECTED, () -> membership.disconnected().size())
                .description("The known proxies that lost contact with the controller; they may still serve until they leave or are fenced").register(registry);
    }
}
