// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

/** The two clusters of a switchover. */
public enum ClusterName {
    OLD,
    NEW;

    public ClusterName peer() {
        return this == OLD ? NEW : OLD;
    }
}
