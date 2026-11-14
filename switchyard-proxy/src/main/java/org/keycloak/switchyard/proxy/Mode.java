// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

/** The cutover modes of the proxy (C-10). */
public enum Mode {
    OLD,
    DRAINING_TO_NEW,
    NEW,
    DRAINING_TO_OLD
}
