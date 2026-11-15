// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * A membership in a group of an organization (R-SPI-6).
 *
 * @param groupPath the group's path within the organization
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record OrganizationGroupMembership(
        String organizationAlias,
        String groupPath) {
}
