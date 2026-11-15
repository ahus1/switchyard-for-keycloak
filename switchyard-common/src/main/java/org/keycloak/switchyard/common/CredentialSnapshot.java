// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * A stored credential of any type, copied with its ID (R-SPI-6).
 *
 * @param createdDate epoch milliseconds
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CredentialSnapshot(
        String id,
        String type,
        String userLabel,
        Long createdDate,
        String secretData,
        String credentialData) {

    @Override
    public String toString() {
        return "CredentialSnapshot[id=" + id + ", type=" + type + "]";
    }
}
