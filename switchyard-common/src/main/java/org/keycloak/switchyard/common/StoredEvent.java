// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * A user event as the source wrote it to its event store (R-WIRE-13, D-88).
 * <p>
 * The nested event has the field names of Keycloak's {@code EventRepresentation}, and the event is no user change, so {@link #userId()} is {@code null}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record StoredEvent(Event event) implements SwitchyardPayload {

    public static final String TYPE = "STORED_EVENT";

    @Override
    public String userId() {
        return null;
    }

    /**
     * @param time epoch milliseconds
     * @param type the name of the event type, a string so that a type of a newer source survives
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Event(String id, long time, String type, String realmId, String clientId, String userId, String sessionId, String ipAddress,
            String error, Map<String, String> details) {
    }
}
