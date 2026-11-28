// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.runtime.Startup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * The proxy's build info, registered at start (R-MET-18); each package registers its own meters in its metrics class, such as
 * {@link org.keycloak.switchyard.proxy.queue.QueueMetrics} (R-MET-9, D-218, D-293).
 */
@Startup
@ApplicationScoped
public class ProxyMetrics {

    static final String BUILD_INFO = "switchyard.build.info";

    @Inject
    public ProxyMetrics(MeterRegistry registry, @ConfigProperty(name = "quarkus.application.version") String version) {
        Gauge.builder(BUILD_INFO, () -> 1).tag("version", version)
                .description("The version of the Switchyard proxy").register(registry);
    }
}
