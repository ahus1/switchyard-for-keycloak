// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import jakarta.enterprise.context.ApplicationScoped;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.WireHeaders;

/**
 * The Keycloak version and the extension's Switchyard version each cluster last reported on an ingestion request,
 * an apply response or a capture answer (R-STA-1, R-STA-6, R-STA-9, R-WIRE-6).
 */
@ApplicationScoped
public class ClusterVersions {

    private static final int MAX_LENGTH = 64;

    private final Map<ClusterName, String> keycloak = new ConcurrentHashMap<>();
    private final Map<ClusterName, String> switchyard = new ConcurrentHashMap<>();

    /** Records the versions in the headers that {@code header} looks up by name. */
    public void record(ClusterName cluster, Function<String, String> header) {
        put(keycloak, cluster, header.apply(WireHeaders.KEYCLOAK_VERSION));
        put(switchyard, cluster, header.apply(WireHeaders.SWITCHYARD_VERSION));
    }

    /** The last reported Keycloak version, or null if the cluster has not reported one since the proxy started. */
    public String keycloak(ClusterName cluster) {
        return keycloak.get(cluster);
    }

    /** The last reported version of the cluster's extension, or null if it has not reported one since the proxy started. */
    public String switchyard(ClusterName cluster) {
        return switchyard.get(cluster);
    }

    private static void put(Map<ClusterName, String> versions, ClusterName cluster, String version) {
        if (version != null && !version.isBlank() && version.length() <= MAX_LENGTH) {
            versions.put(cluster, version);
        }
    }
}
