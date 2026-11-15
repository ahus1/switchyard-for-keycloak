// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * A membership in an organization (R-SPI-6).
 *
 * @param membershipType {@code MANAGED} or {@code UNMANAGED}, as Keycloak names them
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record OrganizationMembership(
        String alias,
        String membershipType) {

    public static final String MANAGED = "MANAGED";
    public static final String UNMANAGED = "UNMANAGED";
}
