// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * A client session of a user session, identified by client ID, not UUID.
 *
 * @param started   client session start, epoch seconds
 * @param timestamp client session timestamp, epoch seconds
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ClientSessionSnapshot(
        String clientId,
        String redirectUri,
        String action,
        Integer started,
        Integer timestamp,
        Map<String, String> notes) {
}
