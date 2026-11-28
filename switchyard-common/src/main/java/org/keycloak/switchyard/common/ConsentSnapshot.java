// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * A consent of the user to a client (R-SPI-6, D-22).
 *
 * @param clientScopes  names of the granted client scopes, without the client itself
 * @param clientGranted {@code true} if the consent grants the client itself as a scope, as a client's ID may equal a scope's name (R-SPI-71)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ConsentSnapshot(
        String clientId,
        List<String> clientScopes,
        Boolean clientGranted) {

    /** A consent that does not grant the client itself. */
    public ConsentSnapshot(String clientId, List<String> clientScopes) {
        this(clientId, clientScopes, null);
    }
}
