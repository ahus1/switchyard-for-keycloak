// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

/** Hands out the {@code seqId} values (C-4, C-12). */
public interface Sequencer {

    /** Returns a value strictly greater than every value returned before, on any instance. */
    long next();
}
