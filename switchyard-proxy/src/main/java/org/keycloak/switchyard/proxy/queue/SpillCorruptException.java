// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

/**
 * A spilled record that cannot be read, decrypted or trusted: a short or inconsistent header, a missing file, a wrong tag or a wrong associated data
 * (R-PRX-80).
 * The caller fails the spill of its target.
 */
public final class SpillCorruptException extends Exception {

    private static final long serialVersionUID = 1L;

    SpillCorruptException(String message) {
        super(message);
    }

    SpillCorruptException(String message, Throwable cause) {
        super(message, cause);
    }
}
