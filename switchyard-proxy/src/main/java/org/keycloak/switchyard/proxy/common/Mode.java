// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

/** The cutover modes of the proxy (C-10). */
public enum Mode {
    BLUE,
    DRAINING_TO_GREEN,
    GREEN,
    DRAINING_TO_BLUE;

    public boolean draining() {
        return this == DRAINING_TO_GREEN || this == DRAINING_TO_BLUE;
    }
}
