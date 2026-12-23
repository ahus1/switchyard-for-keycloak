// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import io.quarkus.runtime.configuration.MemorySize;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import io.smallrye.config.WithName;
import org.keycloak.switchyard.common.ClusterName;

/** Proxy configuration (R-CFG-1). The public and management ports are {@code quarkus.http.port} and {@code quarkus.management.port}. */
@ConfigMapping(prefix = "switchyard")
public interface SwitchyardConfig {

    /** Shared secret for machine-to-machine and management calls; there is no default (R-CFG-2). */
    String secret();

    /** Minimum length of the shared secret in bytes of UTF-8 (R-CFG-11), checked when {@link BearerAuth} starts. */
    int MIN_SECRET_BYTES = 32;

    /** The role of this process, {@code proxy} or {@code controller}; there is no default (R-CFG-18). */
    Role role();

    /** The role-specific options of a proxy that needs a controller (R-CFG-1). */
    Controller controller();

    /**
     * The stable, unique identity of this proxy instance, such as the Pod UID; the controller keys the proxy's registration by it (R-PRX-127).
     * Required for the proxy role, ignored by the controller.
     */
    Optional<String> instanceId();

    @WithDefault("BLUE")
    Mode initialMode();

    @WithDefault("200ms")
    Duration forwardTimeout();

    Delivery delivery();

    Queue queue();

    Readiness readiness();

    Hold hold();

    Connection connection();

    Drain drain();

    @WithDefault("64K")
    MemorySize tokenBodyLimit();

    Clusters clusters();

    StateFile state();

    Status status();

    Freeze freeze();

    /** Addresses and CIDR ranges of upstream proxies whose forwarding headers name the client (R-PRX-17); none by default. */
    Optional<List<String>> trustedProxies();

    /**
     * The type of the forwarding headers, as Keycloak's {@code --proxy-headers}: {@code forwarded} or {@code xforwarded}.
     * It is the type of the headers the proxy reads from a trusted proxy and of the headers it sends to the clusters.
     */
    @WithDefault("forwarded")
    ProxyHeaders proxyHeaders();

    enum ProxyHeaders {
        FORWARDED,
        XFORWARDED
    }

    /** Path of the operator's YAML file of write rules, which the proxy classifies before its built-in rules (R-CFG-12); none by default. */
    Optional<String> rulesFile();

    interface Controller {
        /** Base URL of the controller's regular listener, which the proxy calls for its desired state and the hold; required for the proxy role (R-CFG-1). */
        Optional<URI> url();
    }

    interface Freeze {
        /** What a refused write tells its caller, before the reference; it must not be blank (R-CFG-14). */
        @WithDefault("This change is paused while Keycloak is being upgraded; try again later or contact your administrator")
        String message();
    }

    interface Status {
        /** Whether the status page shows in full only with the shared secret as a bearer token; without it, only the name, the logo and that the proxy runs (R-STA-12). */
        @WithDefault("false")
        boolean requireSecret();
    }

    interface StateFile {
        /** Directory of the state file, relative to the working directory (R-CFG-7). */
        @WithDefault("data")
        String directory();

        /** Whether the proxy persists its state; {@code false} for the {@code dev} and {@code test} profiles (R-PRX-35). */
        @WithDefault("true")
        boolean enabled();
    }

    interface Queue {
        /**
         * Maximum JSON size of a target's pending and in-flight batches; beyond it, the proxy rejects new batches (R-DLV-10).
         * With the spill on it bounds memory and disk together; with the spill off it is ignored (R-PRX-75).
         */
        @WithDefault("2G")
        MemorySize maxSize();

        /** The bytes of batches in memory per target; at least {@code 1K}, checked at start (R-CFG-16). */
        @WithDefault("64M")
        MemorySize memorySize();

        /** Directory of the spill files, relative to the working directory; an empty value turns the spill off (R-CFG-16, R-PRX-72, R-PRX-75). */
        @WithDefault("spill")
        Optional<String> spillDirectory();
    }

    interface Delivery {
        /** Maximum concurrent deliveries per target. */
        @WithDefault("8")
        int concurrency();

        /** First retry delay after a failed attempt; it doubles per attempt up to {@link #maxBackoff()} (R-DLV-5). */
        @WithDefault("100ms")
        Duration initialBackoff();

        @WithDefault("10s")
        Duration maxBackoff();

        /** How long a batch may keep failing before the proxy stops retrying it and counts it as failed; only the time while the target is ready counts (R-DLV-5). */
        @WithDefault("5m")
        Duration maxRetryTime();

        /** Safety-net period of the delivery worker; it also runs on wake-ups. */
        @WithDefault("1s")
        Duration pollInterval();

        /** Time limit of one apply request. */
        @WithDefault("30s")
        Duration requestTimeout();
    }

    interface Drain {
        /** How long a drain lasts before it ends through the closing step, unless a cutover request names its own time (R-PRX-42). */
        @WithDefault("60s")
        Duration time();

        /** The outstanding obligations of the epoch above which a source refuses a cutover or rollback (R-PRX-162). */
        @WithDefault("100000")
        long maxBacklog();
    }

    interface Connection {
        /** How long a pooled connection to a cluster stays open before the proxy closes it once its requests have finished (R-PRX-48). */
        @WithDefault("2m")
        Duration maxLifetime();
    }

    interface Hold {
        /** How long a request waits while a queued batch for its target names its user or session (R-PRX-19). */
        @WithDefault("2s")
        Duration timeout();

        /** Maximum held requests per target; further requests are forwarded without a hold (R-PRX-21). */
        @WithDefault("1000")
        int maxRequests();
    }

    interface Readiness {
        /** Pause between two reads of a cluster's capture report (R-DLV-1). */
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
    }
}
