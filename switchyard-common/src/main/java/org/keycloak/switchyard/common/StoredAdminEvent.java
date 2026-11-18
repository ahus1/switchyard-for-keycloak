// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * An admin event as the source wrote it to its event store (R-WIRE-14, D-88).
 * <p>
 * The nested event has the field names of Keycloak's {@code AdminEventRepresentation}, and the event is no user change, so {@link #userId()} is {@code null}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record StoredAdminEvent(Event event) implements SwitchyardPayload {

    public static final String TYPE = "STORED_ADMIN_EVENT";

    @Override
    public String userId() {
        return null;
    }

    /**
     * @param time epoch milliseconds
     * @param operationType the name of the operation type, a string so that a type of a newer source survives
     * @param representation the representation, only if the source stored it
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Event(String id, long time, String realmId, AuthDetails authDetails, String operationType, String resourceType, String resourcePath,
            String representation, String error, Map<String, String> details) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AuthDetails(String realmId, String clientId, String userId, String ipAddress) {
    }
}
