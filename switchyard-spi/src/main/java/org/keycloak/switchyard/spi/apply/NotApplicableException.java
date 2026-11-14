// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

/**
 * An item references something that does not exist on the target (R-APL-7).
 */
public final class NotApplicableException extends RuntimeException {

    public NotApplicableException(String reason) {
        super(reason);
    }
}
