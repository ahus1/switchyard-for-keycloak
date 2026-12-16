// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.StoredAdminEvent;
import org.keycloak.switchyard.common.StoredEvent;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardPayload;

class NightlyEventsIT {

    private static final String CUSTOM = "SWITCHYARD_TEST_EVENT";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        assumeTrue(E2eSettings.isNightly(E2eSettings.load().greenVersion()), "custom event provider is installed only on the nightly");
        environment = SharedEnvironment.get();
    }

    @Test
    void builtInEventsReachTheOtherVersionInBothDirections() {
        checkBuiltInEvents(environment.blueNode(), environment.greenNode());
        checkBuiltInEvents(environment.greenNode(), environment.blueNode());
    }

    private void checkBuiltInEvents(KeycloakNode source, KeycloakNode target) {
        SharedEnvironment.TestUser user = createUser(source);
        SharedEnvironment.awaitDelivered(environment);
        JsonNode originalConfig = source.admin().get(REALM_PATH + "/events/config");
        ObjectNode config = originalConfig.deepCopy();
        config.put("eventsEnabled", true);
        config.set("enabledEventTypes", JSON.valueToTree(List.of("LOGIN", "CODE_TO_TOKEN", "REFRESH_TOKEN", "LOGOUT")));
        source.admin().put(REALM_PATH + "/events/config", config);
        try {
            Browser browser = new Browser(environment.publicUrl(), source.baseUrl());
            String secret = environment.secrets().clientSecret();
            JsonNode login = browser.login(user.username(), user.password(), secret);
            JsonNode refreshed = browser.refresh(login.get("refresh_token").asText(), secret);
            browser.logout(refreshed.get("refresh_token").asText(), secret);
        } finally {
            source.admin().put(REALM_PATH + "/events/config", originalConfig);
        }
        SharedEnvironment.awaitDelivered(environment);
        JsonNode sourceEvents = events(source, user.id());
        JsonNode targetEvents = events(target, user.id());
        List<String> types = new ArrayList<>();
        for (JsonNode event : sourceEvents) {
            types.add(event.path("type").asText());
            JsonNode mirror = findById(targetEvents, event.path("id").asText());
            for (String field : List.of("id", "time", "type", "clientId", "userId", "sessionId", "ipAddress", "error", "details")) {
                assertEquals(event.path(field), mirror.path(field), field + " for " + event);
            }
        }
        assertTrue(types.containsAll(List.of("LOGIN", "REFRESH_TOKEN", "LOGOUT")), types.toString());
        List<SwitchyardPayload> again = new ArrayList<>();
        sourceEvents.forEach(event -> again.add(new StoredEvent(JSON.convertValue(event, StoredEvent.Event.class))));
        ClusterName cluster = ClusterName.valueOf(source.name());
        String version = cluster == ClusterName.BLUE ? E2eSettings.load().blueVersion() : E2eSettings.load().greenVersion();
        SwitchyardBatch batch = Sealing.batch(cluster, version, List.of(), List.of(), null, again, null, null);
        assertEquals(204, SharedEnvironment.apply(target, environment.secrets().switchyardSecret(), batch).statusCode());
        assertEquals(targetEvents, events(target, user.id()), "reapplying the same events is idempotent");
    }

    @Test
    void customEventIsStoredAndSkippedOnTheOlderTargetButRollbackSendsNothing() {
        KeycloakNode source = environment.greenNode();
        KeycloakNode target = environment.blueNode();
        SharedEnvironment.TestUser user = createUser(source);
        SharedEnvironment.awaitDelivered(environment);
        String path = REALM_PATH + "/switchyard-nightly-test/events/" + user.id();
        JsonNode originalConfig = source.admin().get(REALM_PATH + "/events/config");
        source.admin().put(REALM_PATH, Map.of("eventsEnabled", true));
        try {
            assertEquals(204, source.admin().send("POST", path + "?rollback=true", "{}").statusCode());
            SharedEnvironment.awaitDelivered(environment);
            assertEquals(0, events(source, user.id()).size(), "rolled-back event on source");
            assertEquals(0, events(target, user.id()).size(), "rolled-back event on target");

            assertEquals(204, source.admin().send("POST", path, "{}").statusCode());
        } finally {
            source.admin().put(REALM_PATH + "/events/config", originalConfig);
        }
        SharedEnvironment.awaitDelivered(environment);
        JsonNode stored = events(source, user.id());
        assertEquals(1, stored.size(), stored.toString());
        assertEquals(CUSTOM, stored.get(0).path("type").asText());
        assertEquals("custom-event", stored.get(0).path("details").path("test").asText());
        assertEquals(0, events(target, user.id()).size(), "the older target cannot resolve the custom type");
        assertTrue(target.logs().contains("Skipped the stored user event " + stored.get(0).path("id").asText() + " of the unknown type " + CUSTOM));
        String eventId = stored.get(0).path("id").asText();
        String dispatched = source.logs().lines().filter(line -> line.contains("Dispatched batch") && line.contains(eventId)).findFirst().orElseThrow();
        assertFalse(dispatched.contains("SESSION_SYNC"), dispatched);
        assertFalse(dispatched.contains("SESSION_LOGOUT"), dispatched);
        assertNull(SharedEnvironment.session(source, user.id(), "switchyard-test-no-session"));
        assertNull(SharedEnvironment.session(target, user.id(), "switchyard-test-no-session"));
    }

    @Test
    void registeredCustomTypeAndAnUnrelatedItemApplyDespiteAnUnknownType() {
        E2eSettings settings = E2eSettings.load();
        checkMixedBatch(environment.greenNode(), ClusterName.BLUE, settings.blueVersion(), true);
        checkMixedBatch(environment.blueNode(), ClusterName.GREEN, settings.greenVersion(), false);
    }

    private void checkMixedBatch(KeycloakNode target, ClusterName source, String version, boolean customKnown) {
        String realmId = target.admin().get(REALM_PATH).path("id").asText();
        String userId = UUID.randomUUID().toString();
        String customId = UUID.randomUUID().toString();
        String adminId = UUID.randomUUID().toString();
        long time = System.currentTimeMillis();
        StoredEvent custom = new StoredEvent(new StoredEvent.Event(customId, time, CUSTOM, realmId, null, userId,
                null, "10.0.0.1", null, Map.of("test", "synthetic")));
        StoredEvent unknown = new StoredEvent(new StoredEvent.Event(UUID.randomUUID().toString(), time, "UNKNOWN_TEST_EVENT", realmId, null, userId,
                null, null, null, null));
        StoredAdminEvent admin = new StoredAdminEvent(new StoredAdminEvent.Event(adminId, time, realmId,
                new StoredAdminEvent.AuthDetails(realmId, "admin-cli", userId, "10.0.0.1"),
                "CREATE", "USER", "users/" + userId, null, null, null));
        SwitchyardBatch batch = Sealing.batch(source, version, List.of(), List.of(), null, List.of(unknown, custom, admin), null, null);
        assertEquals(204, SharedEnvironment.apply(target, environment.secrets().switchyardSecret(), batch).statusCode());
        SwitchyardBatch again = Sealing.batch(source, version, List.of(), List.of(), null, List.of(unknown, custom, admin), null, null);
        assertEquals(204, SharedEnvironment.apply(target, environment.secrets().switchyardSecret(), again).statusCode());
        JsonNode stored = events(target, userId);
        assertEquals(customKnown ? 1 : 0, stored.size(), stored.toString());
        if (customKnown) {
            assertEquals(customId, stored.get(0).path("id").asText());
            assertEquals(CUSTOM, stored.get(0).path("type").asText());
            assertEquals("synthetic", stored.get(0).path("details").path("test").asText());
        } else {
            assertTrue(target.logs().contains("Skipped the stored user event " + customId + " of the unknown type " + CUSTOM));
        }
        JsonNode admins = target.admin().get(REALM_PATH + "/admin-events?resourcePath=users/" + userId);
        assertEquals(1, admins.size(), admins.toString());
        assertEquals(adminId, findById(admins, adminId).path("id").asText());
        assertTrue(target.logs().contains("of the unknown type UNKNOWN_TEST_EVENT"));
    }

    private static JsonNode events(KeycloakNode node, String userId) {
        return node.admin().get(REALM_PATH + "/events?user=" + userId);
    }

    private static JsonNode findById(JsonNode events, String id) {
        for (JsonNode event : events) {
            if (id.equals(event.path("id").asText())) {
                return event;
            }
        }
        throw new AssertionError("event " + id + " not found in " + events);
    }
}
