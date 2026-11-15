// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The body of {@code POST /admin/realms/{realm}/switchyard/resync}, which the SPI also prints for a failed dispatch (R-RSY-1, R-SPI-25).
 *
 * @param users    the IDs of users to send as they are now
 * @param sessions the sessions to send as they are now, in both their online and offline form
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ResyncRequest(List<String> users, List<Session> sessions) {

    /**
     * @param userId the session's user, or {@code null} when the source could not find it (R-SPI-21)
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Session(String id, String userId) {
    }
}
