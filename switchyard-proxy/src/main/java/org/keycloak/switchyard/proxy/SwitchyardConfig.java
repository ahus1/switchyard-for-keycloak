// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import io.quarkus.runtime.configuration.MemorySize;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import io.smallrye.config.WithName;
import java.net.URI;
import java.time.Duration;

/** Proxy configuration (R-CFG-1). The public and management ports are {@code quarkus.http.port} and {@code quarkus.management.port}. */
@ConfigMapping(prefix = "switchyard")
public interface SwitchyardConfig {

    /** Shared secret for machine-to-machine and management calls; there is no default (R-CFG-2). */
    String secret();

    @WithDefault("OLD")
    Mode initialMode();

    @WithDefault("200ms")
    Duration forwardTimeout();

    Delivery delivery();

    @WithDefault("64K")
    MemorySize tokenBodyLimit();

    Clusters clusters();

    interface Delivery {
        /** Maximum concurrent deliveries per target. */
        @WithDefault("8")
        int concurrency();
    }

    interface Clusters {
        @WithName("old")
        Cluster oldCluster();

        @WithName("new")
        Cluster newCluster();
    }

    interface Cluster {
        /** Base URL of the cluster's public Keycloak endpoint. */
        URI url();

        /** Base URL of the cluster's management interface, where {@code /health/ready} lives. */
        URI managementUrl();
    }
}
