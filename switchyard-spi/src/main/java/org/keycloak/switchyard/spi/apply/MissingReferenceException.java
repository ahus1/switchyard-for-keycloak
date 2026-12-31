// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import org.keycloak.switchyard.common.MissingReference;

/**
 * An item names an object that does not exist on the target, which an edit on this cluster may still add, so the source retries (R-APL-7, R-SPI-127).
 */
public final class MissingReferenceException extends NotApplicableException {

    private final MissingReference missing;

    public MissingReferenceException(MissingReference.Kind kind, String name, String reason) {
        super(reason);
        this.missing = new MissingReference(kind, name);
    }

    public MissingReference missing() {
        return missing;
    }
}
