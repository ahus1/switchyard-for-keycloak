// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.credential;
import static org.keycloak.switchyard.e2e.SharedEnvironment.otp;
import static org.keycloak.switchyard.e2e.SharedEnvironment.otpCounter;

import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.StoredAdminEvent;
import org.keycloak.switchyard.common.StoredEvent;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * The completeness scenario of Milestone 2d (D-95): credential writes without events reach the other cluster.
 * <p>
 * It runs in the shared environment with its own users and leaves the proxy in mode {@code BLUE}.
 * {@code BLUE} has the user cache, whose invalidations carry these writes too (R-SPI-37), so {@link StatelessIT} repeats
 * steps 1 and 2 on a cluster without it, which only the wrapped user provider covers.
 */
class CompletenessIT {

    static final String OTP_SECRET = "switchyard-hotp-secret";
    static final String REFRESH_SERVICE_CLIENT = "switchyard-service-refresh";
    static final String SERVICE_CLIENT = "switchyard-service";

    private static final ObjectMapper JSON = new ObjectMapper();

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    /** Step 1, R-SPI-46, L-8: a changed credential label, which emits no event, shows on GREEN without a login. */
    @Test
    void credentialLabelChangeReachesGreen() {
        labelChangeReaches(environment, environment.blueNode(), environment.greenNode());
    }

    /** Step 2, R-SPI-46, L-21, KF-13: a HOTP code used in a login abandoned at a required action fails on GREEN. */
    @Test
    void hotpCodeUsedInAnAbandonedLoginFailsOnGreen() {
        usedHotpCodeFailsOn(environment, environment.blueNode(), environment.greenNode());
    }

    /** Step 3, R-SPI-51, D-68: a service-account session with a refresh token survives the cutover to GREEN and back. */
    @Test
    void serviceAccountSessionWithARefreshTokenWorksAfterACutover() {
        ProxyNode proxy = environment.proxy();
        String secret = environment.secrets().clientSecret();
        Browser client = new Browser(environment.publicUrl(), environment.publicUrl()).client(REFRESH_SERVICE_CLIENT);
        JsonNode tokens = client.clientCredentials(secret);
        String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
        String userId = Browser.claims(tokens.get("access_token").asText()).get("sub").asText();
        SharedEnvironment.awaitNoBacklog(environment);
        assertNotNull(SharedEnvironment.session(environment.greenNode(), userId, sid), "the session on GREEN");
        try {
            proxy.cutover("DRAINING_TO_GREEN");
            proxy.cutover("GREEN");
            JsonNode onGreen = client.refresh(tokens.get("refresh_token").asText(), secret);
            assertEquals(sid, Browser.claims(onGreen.get("refresh_token").asText()).get("sid").asText());
            proxy.cutover("DRAINING_TO_BLUE");
            proxy.cutover("BLUE");
            JsonNode onBlue = client.refresh(onGreen.get("refresh_token").asText(), secret);
            assertEquals(sid, Browser.claims(onBlue.get("refresh_token").asText()).get("sid").asText());
        } finally {
            String mode = proxy.status().get("mode").asText();
            if (mode.equals("GREEN")) {
                proxy.cutover("DRAINING_TO_BLUE");
            }
            if (!mode.equals("BLUE")) {
                proxy.cutover("BLUE");
            }
        }
    }

    /** Step 4, R-SPI-52: a client without refresh tokens for the grant gets a transient session, which sends nothing. */
    @Test
    void transientServiceAccountSessionSendsNothing() {
        SharedEnvironment.awaitNoBacklog(environment);
        long before = SharedEnvironment.accepted("GREEN");
        JsonNode tokens = new Browser(environment.publicUrl(), environment.blueNode().baseUrl()).client(SERVICE_CLIENT)
                .clientCredentials(environment.secrets().clientSecret());
        assertNull(tokens.get("refresh_token"), "no refresh token");
        SharedEnvironment.awaitNoBacklog(environment);
        assertEquals(before, SharedEnvironment.accepted("GREEN"), "batches GREEN's queue accepted");
    }

    /**
     * Step 5, R-SPI-53, R-SPI-54, R-APL-19, R-APL-20: with events stored on BLUE only, a login, a failed login and a user change reach GREEN
     * with their IDs and times, and the same events delivered again are stored once.
     */
    @Test
    void storedEventsReachGreenOnce() {
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        TestUser user = createUser(blue);
        try {
            blue.admin().put(REALM_PATH, Map.of("eventsEnabled", true, "adminEventsEnabled", true, "adminEventsDetailsEnabled", true));
            new Browser(environment.publicUrl(), blue.baseUrl()).login(user.username(), user.password(), environment.secrets().clientSecret());
            Browser failing = new Browser(environment.publicUrl(), blue.baseUrl());
            failing.openLoginForm();
            assertThrows(IllegalStateException.class, () -> failing.submitLoginForm(user.username(), "wrong-" + user.password()));
            blue.admin().put(REALM_PATH + "/users/" + user.id(), Map.of("firstName", "Eve"));
        } finally {
            blue.admin().put(REALM_PATH, Map.of("eventsEnabled", false, "adminEventsEnabled", false, "adminEventsDetailsEnabled", false));
        }
        SharedEnvironment.awaitNoBacklog(environment);

        JsonNode events = events(blue, user.id());
        assertTrue(texts(events, "type").containsAll(List.of("LOGIN", "LOGIN_ERROR")), events.toString());
        JsonNode adminEvents = adminEvents(blue, user.id());
        assertEquals(1, adminEvents.size(), adminEvents.toString());
        assertFalse(green.admin().get(REALM_PATH + "/events/config").get("eventsEnabled").asBoolean(), "GREEN stores no events of its own");
        assertEquals(events, events(green, user.id()), "the events on GREEN");
        assertEquals(adminEvents, adminEvents(green, user.id()), "the admin event on GREEN");

        List<SwitchyardPayload> again = new ArrayList<>();
        events.forEach(event -> again.add(new StoredEvent(JSON.convertValue(event, StoredEvent.Event.class))));
        again.add(new StoredAdminEvent(JSON.convertValue(adminEvents.get(0), StoredAdminEvent.Event.class)));
        SwitchyardBatch batch = new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4",
                SwitchyardEnvironment.REALM, System.currentTimeMillis(), List.of(), List.of(), null, again, null, null);
        assertEquals(204, SharedEnvironment.apply(green, environment.secrets().switchyardSecret(), batch).statusCode());
        assertEquals(events, events(green, user.id()), "each event once on GREEN");
        assertEquals(adminEvents, adminEvents(green, user.id()), "the admin event once on GREEN");
    }

    /** Step 6, R-RSY-6: a login event GREEN lost comes back from BLUE through a resync with its ID and time, and one BLUE does not hold is skipped. */
    @Test
    void resyncOfAStoredEventHealsALostEvent() {
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        TestUser user = createUser(blue);
        try {
            blue.admin().put(REALM_PATH, Map.of("eventsEnabled", true));
            new Browser(environment.publicUrl(), blue.baseUrl()).login(user.username(), user.password(), environment.secrets().clientSecret());
        } finally {
            blue.admin().put(REALM_PATH, Map.of("eventsEnabled", false));
        }
        SharedEnvironment.awaitNoBacklog(environment);
        JsonNode login = null;
        for (JsonNode event : events(blue, user.id())) {
            login = "LOGIN".equals(event.get("type").asText()) ? event : login;
        }
        assertNotNull(login, "the login event on BLUE");
        green.admin().delete(REALM_PATH + "/events");
        assertEquals(0, events(green, user.id()).size(), "GREEN lost the event");

        String body = "{\"events\":[{\"id\":\"" + login.get("id").asText() + "\",\"time\":" + login.get("time").asLong() + "},{\"id\":\""
                + UUID.randomUUID() + "\",\"time\":" + login.get("time").asLong() + "}]}";
        HttpResponse<String> response = blue.admin().send("POST", REALM_PATH + "/switchyard/resync", body);
        assertEquals(202, response.statusCode(), response.body());
        SharedEnvironment.awaitNoBacklog(environment);
        assertEquals(JSON.createArrayNode().add(login), events(green, user.id()), "the event back on GREEN, and nothing for the one BLUE does not hold");
    }

    /** Step 5, D-92, KF-14: Keycloak's expiry of admin events, which needs its own JPA store class, runs with the wrapped store. */
    @Test
    void expiryOfAdminEventsRunsWithTheWrappedStore() {
        for (KeycloakNode node : List.of(environment.blueNode(), environment.greenNode())) {
            Await.until(SharedEnvironment.TIMEOUT, "the expiry of admin events on " + node.name(),
                    () -> node.logs().contains("Executed scheduled task ClearExpiredAdminEvents"));
            assertFalse(node.logs().contains("Failed to run scheduled task"), "a failed scheduled task on " + node.name());
        }
    }

    private static JsonNode events(KeycloakNode node, String userId) {
        return node.admin().get(REALM_PATH + "/events?user=" + userId);
    }

    private static JsonNode adminEvents(KeycloakNode node, String userId) {
        return node.admin().get(REALM_PATH + "/admin-events?resourcePath=users/" + userId);
    }

    private static List<String> texts(JsonNode array, String field) {
        List<String> texts = new ArrayList<>();
        array.forEach(node -> texts.add(node.get(field).asText()));
        return texts;
    }

    static void labelChangeReaches(SwitchyardEnvironment environment, KeycloakNode source, KeycloakNode target) {
        TestUser user = createUser(source, otp(OTP_SECRET, "totp", "phone"));
        SharedEnvironment.awaitNoBacklog(environment);
        String credentialId = credential(target, user.id(), "otp").get("id").asText();

        source.admin().putText(REALM_PATH + "/users/" + user.id() + "/credentials/" + credentialId + "/userLabel", "tablet");
        SharedEnvironment.awaitNoBacklog(environment);

        assertEquals("tablet", credential(target, user.id(), "otp").get("userLabel").asText(), "the label on " + target.name());
    }

    static void usedHotpCodeFailsOn(SwitchyardEnvironment environment, KeycloakNode source, KeycloakNode target) {
        TestUser user = createUser(source, otp(OTP_SECRET, "hotp", "token"));
        source.admin().put(REALM_PATH + "/users/" + user.id(), Map.of("requiredActions", List.of("UPDATE_PASSWORD")));
        SharedEnvironment.awaitNoBacklog(environment);
        String code = Browser.hotp(OTP_SECRET, 0);

        new Browser(environment.publicUrl(), source.baseUrl()).otpCode(code).loginUntilPasswordUpdate(user.username(), user.password());
        SharedEnvironment.awaitNoBacklog(environment);

        assertEquals(1, otpCounter(target, user.id()), "the counter on " + target.name());
        IllegalStateException rejected = assertThrows(IllegalStateException.class,
                () -> new Browser(environment.publicUrl(), target.baseUrl()).otpCode(code).loginUntilPasswordUpdate(user.username(), user.password()));
        assertEquals("Keycloak rejected the OTP code", rejected.getMessage());
    }
}
