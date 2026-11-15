// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** Removes a single-use record (R-WIRE-10). */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SingleUseRemove(String key) implements SwitchyardPayload {

    public static final String TYPE = "SINGLE_USE_REMOVE";

    @Override
    public String userId() {
        return null;
    }

    // The key can be a bearer secret (R-CFG-4)
    @Override
    public String toString() {
        return "SingleUseRemove[key=" + SingleUseKeys.hash(key) + "]";
    }
}
