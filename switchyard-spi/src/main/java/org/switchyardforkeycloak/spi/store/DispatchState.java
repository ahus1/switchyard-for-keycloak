// SPDX-License-Identifier: Apache-2.0
package org.switchyardforkeycloak.spi.store;

/** The state of a scheduling row, stored by name. */
public enum DispatchState {
    /** Due for a send at {@code DUE_AT}. */
    PENDING,
    /** Reserved for an attempt that has not started its I/O. */
    RESERVED,
    /** An attempt that may have been sent, until it resolves or its fence expires. */
    IN_FLIGHT,
    /** Accepted into a controller queue incarnation, waiting for its outcome. */
    QUEUED,
    /** Failed permanently, until the operator requeues or removes it. */
    DEAD_LETTER,
    /** Refused as crossing a change of the target, sent again at {@code DUE_AT} or when this cluster applies an item of its entity (R-SPI-122, D-392). */
    PARKED
}
