// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Stores a single-use record with the state it has after the write (R-WIRE-10).
 *
 * @param expiresAt epoch milliseconds, or {@code null} for a write with {@code replace}, which keeps the record's lifespan
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SingleUsePut(String key, Long expiresAt, Map<String, String> notes) implements SwitchyardPayload {

    public static final String TYPE = "SINGLE_USE_PUT";

    @Override
    public String userId() {
        return null;
    }

    // The key can be a bearer secret (R-CFG-4)
    @Override
    public String toString() {
        return "SingleUsePut[key=" + SingleUseKeys.hash(key) + ", expiresAt=" + expiresAt + "]";
    }
}
