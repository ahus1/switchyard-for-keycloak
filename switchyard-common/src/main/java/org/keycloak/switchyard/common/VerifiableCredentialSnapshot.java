// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * A verifiable credential of the user, one per client scope, copied with its ID (R-SPI-68).
 *
 * @param clientScopeId  ID of the client scope that the credential is for
 * @param createdDate    epoch milliseconds
 * @param updatedDate    epoch milliseconds
 * @param userAttributes the user's attributes that the credential carries
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record VerifiableCredentialSnapshot(
        String id,
        String clientScopeId,
        String revision,
        Long createdDate,
        Long updatedDate,
        Map<String, List<String>> userAttributes) {

    @Override
    public String toString() {
        return "VerifiableCredentialSnapshot[id=" + id + ", clientScopeId=" + clientScopeId + "]";
    }
}
