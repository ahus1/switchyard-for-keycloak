// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import io.quarkus.runtime.configuration.MemorySize;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import io.smallrye.config.WithName;
import java.net.URI;
import java.time.Duration;
import org.keycloak.switchyard.common.ClusterName;

/** Proxy configuration (R-CFG-1). The public and management ports are {@code quarkus.http.port} and {@code quarkus.management.port}. */
@ConfigMapping(prefix = "switchyard")
public interface SwitchyardConfig {

    /** Shared secret for machine-to-machine and management calls; there is no default (R-CFG-2). */
    String secret();

    @WithDefault("BLUE")
    Mode initialMode();

    @WithDefault("200ms")
    Duration forwardTimeout();

    Delivery delivery();

    Readiness readiness();

    @WithDefault("64K")
    MemorySize tokenBodyLimit();

    Clusters clusters();

    interface Delivery {
        /** Maximum concurrent deliveries per target. */
        @WithDefault("8")
        int concurrency();

        /** First retry delay after a failed attempt; it doubles per attempt up to {@link #maxBackoff()} (R-DLV-5). */
        @WithDefault("100ms")
        Duration initialBackoff();

        @WithDefault("10s")
        Duration maxBackoff();

        /** Safety-net period of the delivery worker; it also runs on wake-ups. */
        @WithDefault("1s")
        Duration pollInterval();

        /** Time limit of one apply request. */
        @WithDefault("30s")
        Duration requestTimeout();
    }

    interface Readiness {
        /** Pause between two {@code /health/ready} probes of a cluster (R-DLV-1). */
        @WithDefault("1s")
        Duration interval();

        @WithDefault("2s")
        Duration timeout();
    }

    interface Clusters {
        @WithName("blue")
        Cluster blueCluster();

        @WithName("green")
        Cluster greenCluster();

        default Cluster of(ClusterName name) {
            return name == ClusterName.BLUE ? blueCluster() : greenCluster();
        }
    }

    interface Cluster {
        /** Base URL of the cluster's public Keycloak endpoint. */
        URI url();

        /** Base URL of the cluster's management interface, where {@code /health/ready} lives. */
        URI managementUrl();
    }
}
