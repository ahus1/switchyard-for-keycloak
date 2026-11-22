// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import jakarta.enterprise.context.ApplicationScoped;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.keycloak.switchyard.common.ClusterName;

/** The Keycloak version each cluster last reported on an ingestion request, an apply response or a capture answer (R-STA-1, R-STA-6, R-WIRE-6). */
@ApplicationScoped
public class ClusterVersions {

    private static final int MAX_LENGTH = 64;

    private final Map<ClusterName, String> versions = new ConcurrentHashMap<>();

    void record(ClusterName cluster, String version) {
        if (version != null && !version.isBlank() && version.length() <= MAX_LENGTH) {
            versions.put(cluster, version);
        }
    }

    /** The last reported version, or null if the cluster has not reported one since the proxy started. */
    String get(ClusterName cluster) {
        return versions.get(cluster);
    }
}
