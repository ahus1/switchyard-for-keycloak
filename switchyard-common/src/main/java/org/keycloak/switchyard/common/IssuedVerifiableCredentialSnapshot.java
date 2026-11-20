// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * A credential issued from one of the user's verifiable credentials, copied with its ID (R-SPI-68).
 *
 * @param verifiableCredentialId ID of the verifiable credential it was issued from
 * @param clientId               internal ID of the client that received it
 * @param issuedAt               epoch milliseconds
 * @param expiresAt              epoch milliseconds, or {@code null} if it does not expire
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record IssuedVerifiableCredentialSnapshot(
        String id,
        String verifiableCredentialId,
        String clientId,
        String revision,
        Long issuedAt,
        Long expiresAt) {
}
