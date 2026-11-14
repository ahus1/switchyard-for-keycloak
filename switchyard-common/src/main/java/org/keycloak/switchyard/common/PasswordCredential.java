// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * A stored password credential, copied with its ID.
 *
 * @param createdDate epoch milliseconds
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record PasswordCredential(
        String id,
        String type,
        Long createdDate,
        String secretData,
        String credentialData,
        Integer priority) {

    @Override
    public String toString() {
        return "PasswordCredential[id=" + id + ", type=" + type + "]";
    }
}
