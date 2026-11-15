// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * A consent of the user to a client (R-SPI-6, D-22).
 *
 * @param clientScopes names of the granted client scopes
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ConsentSnapshot(
        String clientId,
        List<String> clientScopes) {
}
