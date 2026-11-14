// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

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

    /**
     * While draining, a request goes to the drained-from cluster when a marker names it, otherwise to the drained-to cluster (R-PRX-7).
     * Markers are ignored in the other modes.
     *
     * @param cookieMarker the cluster named by the {@code AUTH_SESSION_ID} marker, or {@code null}
     * @param codeMarker the cluster named by the code marker of a token request, or {@code null}
     */
    static ClusterName route(Mode mode, ClusterName cookieMarker, ClusterName codeMarker) {
        ClusterName drainedTo = defaultCluster(mode);
        boolean draining = mode == Mode.DRAINING_TO_NEW || mode == Mode.DRAINING_TO_OLD;
        if (draining && (cookieMarker != null && cookieMarker != drainedTo || codeMarker != null && codeMarker != drainedTo)) {
            return drainedTo == ClusterName.OLD ? ClusterName.NEW : ClusterName.OLD;
        }
        return drainedTo;
    }
}
