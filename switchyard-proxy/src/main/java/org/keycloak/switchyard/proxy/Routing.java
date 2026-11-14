// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import io.vertx.httpproxy.ProxyRequest;
import org.keycloak.switchyard.common.ClusterName;

/**
 * Chooses the cluster for one public request (R-PRX-2, R-PRX-7).
 * The mode is passed in, so it is read once per request by the caller (R-PRX-14).
 */
final class Routing {

    private Routing() {
    }

    /** The cluster that serves requests without a marker: the drained-to cluster while draining. */
    static ClusterName defaultCluster(Mode mode) {
        return switch (mode) {
            case OLD, DRAINING_TO_OLD -> ClusterName.OLD;
            case NEW, DRAINING_TO_NEW -> ClusterName.NEW;
        };
    }

    /** The extension point for marker-based routing while draining. */
    static ClusterName route(Mode mode, ProxyRequest request) {
        return defaultCluster(mode);
    }
}
