// SPDX-License-Identifier: Apache-2.0
package org.switchyardforkeycloak.spi.store;

/** The terminal outcome of an obligation of a split group, stored by name. */
public enum Outcome {
    /** Applied or otherwise settled. */
    RESOLVED,
    /** Explicitly abandoned, which is not confirmation. */
    ABANDONED
}
