// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

/**
 * An item that cannot apply on the target and does not change with a retry (R-APL-7); a missing object is a {@link MissingReferenceException}.
 */
public class NotApplicableException extends RuntimeException {

    public NotApplicableException(String reason) {
        super(reason);
    }
}
