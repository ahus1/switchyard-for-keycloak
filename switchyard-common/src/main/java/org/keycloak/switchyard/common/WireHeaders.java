// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

/** HTTP headers of the wire contract (R-WIRE-6). */
public final class WireHeaders {

    /** The Keycloak version of the cluster that sends a batch to the proxy or answers an apply request. */
    public static final String KEYCLOAK_VERSION = "Switchyard-Keycloak-Version";

    /** The Switchyard version of the extension that sends a batch, or answers an apply or capture request (R-STA-9). */
    public static final String SWITCHYARD_VERSION = "Switchyard-Version";

    /**
     * The time in epoch milliseconds after which the target must not apply the batch of an apply request, as the proxy may have given up on the
     * request by then (R-DLV-18, D-265).
     */
    public static final String APPLY_BY = "Switchyard-Apply-By";

    /**
     * The time in epoch milliseconds after which the controller must not admit a batch; the source node sends it to the controller only (R-SPI-111, R-ING-9).
     */
    public static final String ACCEPT_BY = "Switchyard-Accept-By";

    /**
     * The target queue incarnation against which the source node checked a batch's order; the source node sends it to the controller only, which
     * refuses the batch for any other queue (R-SPI-115, R-ING-10).
     */
    public static final String QUEUE_ID = "Switchyard-Queue-Id";

    private WireHeaders() {
    }
}
