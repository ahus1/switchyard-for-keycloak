// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

/** The two clusters of a switchover. */
public enum ClusterName {
    BLUE,
    GREEN;

    public ClusterName peer() {
        return this == BLUE ? GREEN : BLUE;
    }
}
