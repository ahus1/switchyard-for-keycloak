// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

/** Names shared by capture and apply. */
public final class Switchyard {

    /** Provider ID of the event listener and of the apply endpoint (R-CFG-6). */
    public static final String PROVIDER_ID = "switchyard";

    /** {@code KeycloakSession} attribute set while an inbound batch is applied; capture skips such sessions (C-7). */
    public static final String MIRROR_INBOUND_APPLY = "MIRROR_INBOUND_APPLY";

    private Switchyard() {
    }
}
