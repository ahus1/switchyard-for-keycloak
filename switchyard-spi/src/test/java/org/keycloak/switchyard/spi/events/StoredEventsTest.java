// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.events;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.keycloak.events.Details;
import org.keycloak.events.Event;
import org.keycloak.events.EventType;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.events.admin.AuthDetails;
import org.keycloak.events.admin.OperationType;
import org.keycloak.events.admin.ResourceType;
import org.keycloak.switchyard.common.StoredAdminEvent;
import org.keycloak.switchyard.common.StoredEvent;

class StoredEventsTest {

    // R-SPI-43, R-SPI-53: stored events travel as written, details without a value included
    @Test
    void anEventTravelsAsWritten() {
        Map<String, String> details = new HashMap<>();
        details.put(Details.USERNAME, "alice");
        details.put(Details.REDIRECT_URI, null);

        assertEquals(new StoredEvent(new StoredEvent.Event("event-1", 1000L, "LOGIN_ERROR", "realm-1", "app", "user-9", "session-9", "10.0.0.1",
                "invalid_user_credentials", details)), StoredEvents.stored(loginError()));
    }

    @Test
    void anAdminEventKeepsItsRepresentationOnlyWhenKeycloakStoresIt() {
        StoredAdminEvent.AuthDetails auth = new StoredAdminEvent.AuthDetails("master-id", "admin-cli", "admin-user", "10.0.0.2");

        assertEquals(new StoredAdminEvent(new StoredAdminEvent.Event("admin-1", 2000L, "realm-1", auth, "UPDATE", "USER", "users/user-9", null,
                null, null)), StoredEvents.stored(adminEvent(), false));
        assertEquals(new StoredAdminEvent(new StoredAdminEvent.Event("admin-1", 2000L, "realm-1", auth, "UPDATE", "USER", "users/user-9",
                "{\"enabled\":true}", null, null)), StoredEvents.stored(adminEvent(), true));
    }

    private static Event loginError() {
        Event event = new Event();
        event.setId("event-1");
        event.setTime(1000L);
        event.setType(EventType.LOGIN_ERROR);
        event.setRealmId("realm-1");
        event.setClientId("app");
        event.setUserId("user-9");
        event.setSessionId("session-9");
        event.setIpAddress("10.0.0.1");
        event.setError("invalid_user_credentials");
        Map<String, String> details = new HashMap<>();
        details.put(Details.USERNAME, "alice");
        details.put(Details.REDIRECT_URI, null);
        event.setDetails(details);
        return event;
    }

    private static AdminEvent adminEvent() {
        AdminEvent event = new AdminEvent();
        event.setId("admin-1");
        event.setTime(2000L);
        event.setRealmId("realm-1");
        AuthDetails auth = new AuthDetails();
        auth.setRealmId("master-id");
        auth.setClientId("admin-cli");
        auth.setUserId("admin-user");
        auth.setIpAddress("10.0.0.2");
        event.setAuthDetails(auth);
        event.setOperationType(OperationType.UPDATE);
        event.setResourceType(ResourceType.USER);
        event.setResourcePath("users/user-9");
        event.setRepresentation("{\"enabled\":true}");
        return event;
    }
}
