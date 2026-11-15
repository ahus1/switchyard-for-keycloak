// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.TIMEOUT;
import static org.keycloak.switchyard.e2e.SharedEnvironment.apply;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitNoBacklog;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.holdInDatabase;
import static org.keycloak.switchyard.e2e.SharedEnvironment.offlineSession;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.common.ClientSessionSnapshot;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.TokenRevoke;
import org.keycloak.switchyard.common.UserUpsert;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * The manual resync of a lost dispatch (T-28, R-E2E-4).
 */
class ResyncIT {

    private static final String RESYNC = REALM_PATH + "/switchyard/resync";
    private static final Pattern RESYNC_BODY = Pattern.compile("Dispatch failed for .*; to resync, send (\\{.*})");

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    @Test
    void resyncFromTheLogHealsALostProfileUpdate() {
        KeycloakNode blueNode = environment.blueNode();
        KeycloakNode greenNode = environment.greenNode();
        TestUser user = createUser(blueNode);
        awaitNoBacklog();
        String path = REALM_PATH + "/users/" + user.id();
        assertEquals("Test", greenNode.admin().get(path).get("firstName").asText());

        ObjectNode representation = (ObjectNode) blueNode.admin().get(path);
        representation.put("firstName", "Healed");
        String body;
        environment.proxy().pause();
        try {
            blueNode.admin().put(path, representation);
            body = resyncBody(blueNode, user.id());
        } finally {
            environment.proxy().unpause();
        }
        assertEquals("{\"users\":[\"" + user.id() + "\"],\"sessions\":[]}", body);
        awaitNoBacklog();
        // The proxy may still read the timed-out request after the pause, so put GREEN back to the state that missed the update.
        apply(greenNode, environment.secrets().switchyardSecret(), new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(),
                ClusterName.BLUE, SwitchyardEnvironment.REALM, System.currentTimeMillis(), List.of(user.id()), List.of(),
                List.of(new UserUpsert(user.id(), null, null, null, "Test", null, null, null, null, null, null, null, null, null, null, null, null,
                        null, null, null)), null));
        assertEquals("Test", greenNode.admin().get(path).get("firstName").asText());

        // A-17: the administrator reaches the active cluster through the proxy.
        AdminClient throughProxy = new AdminClient(environment.publicUrl(), environment.secrets().adminPassword());
        HttpResponse<String> response = throughProxy.send("POST", RESYNC, body);
        assertEquals(202, response.statusCode(), response.body());
        awaitNoBacklog();
        assertEquals("Healed", greenNode.admin().get(path).get("firstName").asText());
    }

    // R-RSY-5: BLUE holds a revocation that GREEN missed, as an applied batch produces no batch
    @Test
    void resyncOfRevokedTokensHealsALostRevocationAndSkipsTokensTheSourceDoesNotHave() {
        KeycloakNode blueNode = environment.blueNode();
        KeycloakNode greenNode = environment.greenNode();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(blueNode);
        String revoked = new Browser(environment.publicUrl(), blueNode.baseUrl()).login(user.username(), user.password(), clientSecret)
                .get("access_token").asText();
        String kept = new Browser(environment.publicUrl(), blueNode.baseUrl()).login(user.username(), user.password(), clientSecret)
                .get("access_token").asText();
        awaitNoBacklog();
        String revokedId = Browser.claims(revoked).get("jti").asText();
        long expiresAt = Browser.claims(revoked).get("exp").asLong() * 1000;
        apply(blueNode, environment.secrets().switchyardSecret(), new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(),
                ClusterName.GREEN, SwitchyardEnvironment.REALM, System.currentTimeMillis(), List.of(), List.of(),
                List.of(new TokenRevoke(revokedId, expiresAt)), null));
        Browser onGreen = new Browser(environment.publicUrl(), greenNode.baseUrl());
        assertFalse(new Browser(environment.publicUrl(), blueNode.baseUrl()).active(revoked, clientSecret), "the token on BLUE");
        assertTrue(onGreen.active(revoked, clientSecret), "the token on GREEN before the resync");

        String body = "{\"revokedTokens\":[{\"id\":\"" + revokedId + "\",\"expiresAt\":" + expiresAt + "},{\"id\":\""
                + Browser.claims(kept).get("jti").asText() + "\",\"expiresAt\":" + expiresAt + "}]}";
        AdminClient throughProxy = new AdminClient(environment.publicUrl(), environment.secrets().adminPassword());
        HttpResponse<String> response = throughProxy.send("POST", RESYNC, body);
        assertEquals(202, response.statusCode(), response.body());
        awaitNoBacklog();
        assertFalse(onGreen.active(revoked, clientSecret), "the healed revocation on GREEN");
        assertTrue(onGreen.active(kept, clientSecret), "a token that BLUE has not revoked");
    }

    // R-E2E-4, D-28: GREEN in the state that a lost sign-out and a lost consent revocation with the online flag leave behind
    @Test
    void resyncOfAUserRemovesTheSessionsAndClientSessionsTheSourceNoLongerHas() {
        KeycloakNode blueNode = environment.blueNode();
        KeycloakNode greenNode = environment.greenNode();
        TestUser user = createUser(blueNode);
        String sid = Browser.claims(new Browser(environment.publicUrl(), blueNode.baseUrl())
                .login(user.username(), user.password(), environment.secrets().clientSecret()).get("refresh_token").asText()).get("sid").asText();
        awaitNoBacklog();
        int now = (int) (System.currentTimeMillis() / 1000);
        String signedOut = UUID.randomUUID().toString();
        String offline = UUID.randomUUID().toString();
        List<SessionSync> leftovers = List.of(
                leftover(signedOut, user, SwitchyardEnvironment.CLIENT_ID, now, null),
                leftover(offline, user, SwitchyardEnvironment.CLIENT_ID, now, Boolean.TRUE),
                leftover(sid, user, "account", now, null));
        assertEquals(204, apply(greenNode, environment.secrets().switchyardSecret(), new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION,
                UUID.randomUUID(), ClusterName.BLUE, SwitchyardEnvironment.REALM, System.currentTimeMillis(), List.of(user.id()),
                List.of(signedOut, offline, sid), List.copyOf(leftovers), null)).statusCode());
        assertNotNull(session(greenNode, user.id(), signedOut), "the session left by the lost sign-out");
        assertNotNull(offlineSession(greenNode, user.id(), offline), "the offline session left by the lost sign-out");
        assertEquals(List.of("account", SwitchyardEnvironment.CLIENT_ID), clients(greenNode, user.id(), sid), "the client session left by the lost revocation");

        AdminClient throughProxy = new AdminClient(environment.publicUrl(), environment.secrets().adminPassword());
        HttpResponse<String> response = throughProxy.send("POST", RESYNC, "{\"users\":[\"" + user.id() + "\"]}");
        assertEquals(202, response.statusCode(), response.body());
        awaitNoBacklog();
        assertNull(session(greenNode, user.id(), signedOut), "the resync removes the online session BLUE does not have");
        assertNull(offlineSession(greenNode, user.id(), offline), "the resync removes the offline session BLUE does not have");
        assertEquals(clients(blueNode, user.id(), sid), clients(greenNode, user.id(), sid), "the resync removes the client session BLUE does not have");
    }

    private static SessionSync leftover(String sid, TestUser user, String clientId, int now, Boolean offline) {
        return new SessionSync(sid, user.id(), user.username(), "127.0.0.1", "openid-connect", false, now, now, Map.of(),
                List.of(new ClientSessionSnapshot(clientId, null, null, now, now, Map.of())), offline);
    }

    // The client IDs of an online session on a node; none if the session is gone.
    private static List<String> clients(KeycloakNode node, String userId, String sid) {
        JsonNode session = session(node, userId, sid);
        List<String> clients = new ArrayList<>();
        if (session != null) {
            session.get("clients").forEach(client -> clients.add(client.asText()));
        }
        return clients.stream().sorted().toList();
    }

    @Test
    void proxyRejectsAResyncFromTheInactiveClusterAndWhileDraining() {
        TestUser user = createUser(environment.blueNode());
        awaitNoBacklog();
        String body = "{\"users\":[\"" + user.id() + "\"]}";

        HttpResponse<String> fromGreen = environment.greenNode().admin().send("POST", RESYNC, body);
        assertEquals(409, fromGreen.statusCode(), fromGreen.body());

        environment.proxy().cutover("DRAINING_TO_GREEN");
        try {
            HttpResponse<String> whileDraining = environment.blueNode().admin().send("POST", RESYNC, body);
            assertEquals(409, whileDraining.statusCode(), whileDraining.body());
        } finally {
            environment.proxy().cutover("BLUE");
        }
    }

    // R-RSY-2: unlike a captured batch, a resync fails when the guard times out
    @Test
    void resyncFailsWhileTheUsersRowStaysLocked() {
        KeycloakNode blueNode = environment.blueNode();
        TestUser user = createUser(blueNode);
        awaitNoBacklog();
        CompletableFuture<String> lock = holdInDatabase(environment::queryBlueDatabase,
                "SELECT 1 FROM user_entity WHERE id = '" + user.id() + "' FOR NO KEY UPDATE", "4.2");
        try {
            HttpResponse<String> response = blueNode.admin().send("POST", RESYNC, "{\"users\":[\"" + user.id() + "\"]}");
            assertEquals(503, response.statusCode(), response.body());
            assertTrue(response.body().contains("\"locked\""), response.body());
        } finally {
            lock.join();
        }
    }

    @Test
    void invalidAndUnauthorizedRequestsAreRejected() throws IOException, InterruptedException {
        KeycloakNode blueNode = environment.blueNode();
        HttpResponse<String> empty = blueNode.admin().send("POST", RESYNC, "{\"users\":[],\"sessions\":[]}");
        assertEquals(400, empty.statusCode(), empty.body());

        TestUser user = createUser(blueNode);
        String accessToken = new Browser(environment.publicUrl(), blueNode.baseUrl())
                .login(user.username(), user.password(), environment.secrets().clientSecret()).get("access_token").asText();
        HttpRequest request = HttpRequest.newBuilder(URI.create(blueNode.baseUrl() + "/admin/realms" + RESYNC))
                .header("Authorization", "Bearer " + accessToken)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString("{\"users\":[\"" + user.id() + "\"]}")).build();
        try (HttpClient http = HttpClient.newHttpClient()) {
            assertEquals(403, http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
        }
    }

    // R-SPI-25: the WARN line of the failed dispatch names the request body
    private static String resyncBody(KeycloakNode node, String userId) {
        AtomicReference<String> body = new AtomicReference<>();
        Await.until(TIMEOUT, "the WARN line of the failed dispatch for " + userId, () -> {
            for (String line : node.logs().split("\\R")) {
                Matcher matcher = RESYNC_BODY.matcher(line);
                if (line.contains("USER_UPSERT " + userId) && matcher.find()) {
                    body.set(matcher.group(1));
                    return true;
                }
            }
            return false;
        });
        assertNotNull(body.get());
        return body.get();
    }
}
