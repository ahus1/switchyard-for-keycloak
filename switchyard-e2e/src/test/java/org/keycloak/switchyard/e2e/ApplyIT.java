// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.accepted;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitNoBacklog;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.common.ClientSessionSnapshot;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.UserUpsert;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * The apply endpoint on the new version (T-6), fed with batches built by the test; capture is covered by {@code CaptureIT}.
 */
class ApplyIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private static SwitchyardEnvironment environment;
    private static KeycloakNode target;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
        target = environment.greenNode();
    }

    @AfterEach
    void resetClock() {
        target.setTimeOffset(0);
    }

    @Test
    void sessionKeepsItsStartTimeAndItsRefreshTokenWorks() {
        Secrets secrets = environment.secrets();
        TestUser user = createUser(environment.blueNode());
        JsonNode tokens = new Browser(environment.publicUrl(), environment.blueNode().baseUrl())
                .login(user.username(), user.password(), secrets.clientSecret());
        String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
        String userId = user.id();
        JsonNode source = session(environment.blueNode(), userId, sid);
        // The proxy has copied the session to GREEN already; remove it there, so the apply below creates it.
        awaitNoBacklog();
        assertEquals(204, apply(target, secrets.switchyardSecret(), batch(new SessionLogout(sid, userId))).statusCode());
        assertFalse(hasSession(userId, sid));
        int started = (int) (source.get("start").asLong() / 1000);
        int lastAccess = (int) (source.get("lastAccess").asLong() / 1000);
        Map<String, String> clientNotes = Map.of("startedAt", Integer.toString(started), "userSessionStartedAt", Integer.toString(started));
        SessionSync sync = new SessionSync(sid, userId, user.username(), source.get("ipAddress").asText(), "openid-connect", false,
                started, lastAccess, Map.of(), List.of(new ClientSessionSnapshot(SwitchyardEnvironment.CLIENT_ID, SwitchyardEnvironment.REDIRECT_URI,
                        "AUTHENTICATE", started, lastAccess, clientNotes)));
        // The target's clock runs a minute ahead, so a start time set by the target would differ from the original (D-11).
        target.setTimeOffset(60);
        long fromGreenBefore = accepted("BLUE");

        assertEquals(204, apply(target, secrets.switchyardSecret(), batch(sync)).statusCode());
        assertEquals(204, apply(target, secrets.switchyardSecret(), batch(sync)).statusCode(), "applying twice");

        JsonNode copied = session(target, userId, sid);
        assertEquals(source.get("start").asLong(), copied.get("start").asLong(), "user session start time");
        assertEquals(source.get("clients"), copied.get("clients"), "client sessions");
        assertEquals(fromGreenBefore, accepted("BLUE"), "an applied batch produces no batch");
        assertTrue(events(target, userId).isEmpty(), "no events on the target");

        JsonNode refreshed = new Browser(environment.publicUrl(), target.baseUrl()).refresh(tokens.get("refresh_token").asText(), secrets.clientSecret());
        assertEquals(sid, Browser.claims(refreshed.get("refresh_token").asText()).get("sid").asText());
    }

    @Test
    void userUpsertCreatesAndUpdatesAUser() {
        Secrets secrets = environment.secrets();
        String userId = UUID.randomUUID().toString();
        String username = "bob-" + userId;
        UserUpsert upsert = new UserUpsert(userId, username, username + "@example.org", true, "Bob", "Builder", true, 1_700_000_000_000L, null,
                List.of("switchyard-user"));

        assertEquals(204, apply(target, secrets.switchyardSecret(), batch(upsert)).statusCode());
        assertEquals(204, apply(target, secrets.switchyardSecret(), batch(upsert)).statusCode(), "applying twice");

        JsonNode user = target.admin().get("/" + SwitchyardEnvironment.REALM + "/users/" + userId);
        assertEquals(username + "@example.org", user.get("email").asText());
        assertEquals(1_700_000_000_000L, user.get("createdTimestamp").asLong());
        assertEquals(List.of("switchyard-user"), roleNames(userId));
        assertTrue(events(target, userId).isEmpty(), "no events on the target");

        UserUpsert withoutRoles = new UserUpsert(userId, null, null, null, null, null, null, null, null, List.of());
        assertEquals(204, apply(target, secrets.switchyardSecret(), batch(withoutRoles)).statusCode());
        assertEquals(List.of(), roleNames(userId), "role mappings are exactly the listed ones");
    }

    @Test
    void logoutRemovesTheSessionAndAcceptsAnAbsentOne() {
        String secret = environment.secrets().switchyardSecret();
        String userId = userId(target, SwitchyardEnvironment.USERNAME);
        String sid = UUID.randomUUID().toString();
        int now = (int) (System.currentTimeMillis() / 1000);
        SessionSync sync = new SessionSync(sid, userId, SwitchyardEnvironment.USERNAME, "127.0.0.1", "openid-connect", false, now, now, Map.of(),
                List.of());
        assertEquals(204, apply(target, secret, batch(sync)).statusCode());
        assertTrue(hasSession(userId, sid));

        assertEquals(204, apply(target, secret, batch(new SessionLogout(sid, userId))).statusCode());
        assertFalse(hasSession(userId, sid));
        assertEquals(204, apply(target, secret, batch(new SessionLogout(sid, userId))).statusCode(), "absent session");
    }

    @Test
    void rejectionRollsBackTheWholeBatch() {
        String secret = environment.secrets().switchyardSecret();
        String userId = UUID.randomUUID().toString();
        int now = (int) (System.currentTimeMillis() / 1000);
        String username = "carol-" + userId;
        UserUpsert upsert = new UserUpsert(userId, username, null, null, null, null, true, null, null, List.of());
        SessionSync sync = new SessionSync(UUID.randomUUID().toString(), userId, username, "127.0.0.1", "openid-connect", false, now, now, Map.of(),
                List.of(new ClientSessionSnapshot("no-such-client", null, null, now, now, Map.of())));

        HttpResponse<String> response = apply(target, secret, batch(upsert, sync));

        assertEquals(422, response.statusCode());
        JsonNode body = read(response.body());
        assertEquals("not_applicable", body.get("error").asText());
        assertEquals(1, body.get("item").asInt());
        assertTrue(body.get("reason").asText().contains("no-such-client"), body.toString());
        assertTrue(target.admin().get("/" + SwitchyardEnvironment.REALM + "/users?exact=true&username=" + username).isEmpty(), "nothing left behind");

        UserUpsert missingRole = new UserUpsert(userId, username, null, null, null, null, true, null, null, List.of("no-such-role"));
        assertEquals(422, apply(target, secret, batch(missingRole)).statusCode());
        assertTrue(target.admin().get("/" + SwitchyardEnvironment.REALM + "/users?exact=true&username=" + username).isEmpty(), "nothing left behind");
    }

    @Test
    void wrongOrMissingSecretIsRejected() {
        String username = "mallory-" + UUID.randomUUID();
        UserUpsert upsert = new UserUpsert(UUID.randomUUID().toString(), username, null, null, null, null, true, null, null, null);
        assertEquals(401, apply(target, "wrong", batch(upsert)).statusCode());
        assertEquals(401, apply(target, null, batch(upsert)).statusCode());
        assertTrue(target.admin().get("/" + SwitchyardEnvironment.REALM + "/users?exact=true&username=" + username).isEmpty());
    }

    @Test
    void unknownItemTypeIsNotApplicable() {
        String body = """
                {"schemaVersion":1,"batchId":"%s","sourceCluster":"BLUE","realm":"%s","createdAt":0,"userIds":[],
                 "items":[{"type":"FUTURE_THING","userId":"x"}]}""".formatted(UUID.randomUUID(), SwitchyardEnvironment.REALM);
        HttpResponse<String> response = post(target, environment.secrets().switchyardSecret(), body);
        assertEquals(422, response.statusCode());
        assertEquals("not_applicable", read(response.body()).get("error").asText());
    }

    private static SwitchyardBatch batch(SwitchyardPayload... items) {
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, SwitchyardEnvironment.REALM,
                System.currentTimeMillis(), List.of(items).stream().map(SwitchyardPayload::userId).distinct().toList(), sessionIds(items), List.of(items),
                null);
    }

    private static List<String> sessionIds(SwitchyardPayload... items) {
        return List.of(items).stream()
                .map(item -> switch (item) {
                    case SessionSync sync -> sync.sessionId();
                    case SessionLogout logout -> logout.sessionId();
                    default -> null;
                })
                .filter(Objects::nonNull)
                .distinct()
                .toList();
    }

    private static HttpResponse<String> apply(KeycloakNode node, String secret, SwitchyardBatch batch) {
        try {
            return post(node, secret, MAPPER.writeValueAsString(batch));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static HttpResponse<String> post(KeycloakNode node, String secret, String body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(node.baseUrl() + "/realms/" + SwitchyardEnvironment.REALM + "/switchyard/apply"))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (secret != null) {
            request.header("Authorization", "Bearer " + secret);
        }
        try {
            return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static String userId(KeycloakNode node, String username) {
        return node.admin().get("/" + SwitchyardEnvironment.REALM + "/users?exact=true&username=" + username).get(0).get("id").asText();
    }

    private static JsonNode session(KeycloakNode node, String userId, String sid) {
        for (JsonNode session : node.admin().get("/" + SwitchyardEnvironment.REALM + "/users/" + userId + "/sessions")) {
            if (session.get("id").asText().equals(sid)) {
                return session;
            }
        }
        throw new AssertionError("No session " + sid + " on " + node.name());
    }

    private static boolean hasSession(String userId, String sid) {
        for (JsonNode session : target.admin().get("/" + SwitchyardEnvironment.REALM + "/users/" + userId + "/sessions")) {
            if (session.get("id").asText().equals(sid)) {
                return true;
            }
        }
        return false;
    }

    private static JsonNode events(KeycloakNode node, String userId) {
        return node.admin().get("/" + SwitchyardEnvironment.REALM + "/events?user=" + userId);
    }

    private static List<String> roleNames(String userId) {
        List<String> names = new ArrayList<>();
        target.admin().get("/" + SwitchyardEnvironment.REALM + "/users/" + userId + "/role-mappings/realm").forEach(role -> names.add(role.get("name").asText()));
        return names;
    }

    private static JsonNode read(String body) {
        try {
            return MAPPER.readTree(body);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
