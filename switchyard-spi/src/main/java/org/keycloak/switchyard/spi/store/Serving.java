// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.store;

import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.ClusterName;

/**
 * The serving cluster: the destination of the decision a cluster stores, for every kind of decision, at its commit site and as a copy (D-386).
 * During a drain it is the drain's target, after a cancel the return cluster.
 */
public final class Serving {

    private Serving() {
    }

    /** The serving cluster, or {@code null} without a stored decision. */
    public static ClusterName of(CaptureRecord stored) {
        return stored == null ? null : stored.destination();
    }

    /** Whether {@code cluster} serves according to the stored decision. */
    public static boolean serves(CaptureRecord stored, ClusterName cluster) {
        return cluster != null && cluster == of(stored);
    }
}
