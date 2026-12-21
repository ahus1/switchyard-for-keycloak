// SPDX-License-Identifier: Apache-2.0
package org.switchyardforkeycloak.spi.store;

/** The state of a fixed source cut, stored by name. */
public enum CutState {
    /** Taken and not yet decided. */
    OPEN,
    /** Its switch decision committed. */
    COMPLETED,
    /** Invalidated by an administrative removal or a queue replacement. */
    INVALIDATED
}
