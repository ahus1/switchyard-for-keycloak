// SPDX-License-Identifier: Apache-2.0
package org.switchyardforkeycloak.spi.store;

/**
 * Spreads the timestamp indexes of the outbox and dispatch rows across stable buckets by original group, as Keycloak 26.8 spreads its session
 * expiration indexes, so concurrent inserts do not all land on the same index page (D-363).
 */
public final class Buckets {

    public static final int COUNT = 64;

    private Buckets() {
    }

    /** The bucket of an original group, the same for all its obligations and scheduling rows, on every node and across restarts. */
    public static short of(String originalGroupId) {
        return (short) Math.floorMod(originalGroupId.hashCode(), COUNT);
    }
}
