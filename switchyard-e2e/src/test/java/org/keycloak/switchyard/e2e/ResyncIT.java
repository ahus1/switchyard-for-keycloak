// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.apply;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.clients;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.offlineSession;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.common.ClientSessionSnapshot;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.TokenRevoke;
import org.keycloak.switchyard.common.UserUpsert;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * The manual resync of a lost dispatch (T-28, R-E2E-4).
 */
class ResyncIT {

    private static final String RESYNC = REALM_PATH + "/switchyard/resync";
    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    // D-85: the administrator sends the resync to the cluster that holds the current state, not through the proxy
    @Test
    void resyncHealsALostProfileUpdate() {
        KeycloakNode blueNode = environment.blueNode();
        KeycloakNode greenNode = environment.greenNode();
        TestUser user = createUser(blueNode);
        awaitDelivered();
        String path = REALM_PATH + "/users/" + user.id();
        assertEquals("Test", greenNode.admin().get(path).get("firstName").asText());

        ObjectNode representation = (ObjectNode) blueNode.admin().get(path);
        representation.put("firstName", "Healed");
        blueNode.admin().put(path, representation);
        awaitDelivered();
        // GREEN loses the update, as a restored backup or a removed dead letter would lose it
        apply(greenNode, environment.secrets().switchyardSecret(), Sealing.batch(ClusterName.BLUE, "26.6.4", List.of(user.id()), List.of(), null,
                List.of(new UserUpsert(user.id(), null, null, null, "Test", null, null, null, null, null, null, null, null, null, null, null, null,
                        null, null, null, null, null)), null, null));
        assertEquals("Test", greenNode.admin().get(path).get("firstName").asText());

        HttpResponse<String> response = blueNode.admin().send("POST", RESYNC, "{\"users\":[\"" + user.id() + "\"],\"sessions\":[]}");
        assertEquals(202, response.statusCode(), response.body());
        awaitDelivered();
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
        awaitDelivered();
        String revokedId = Browser.claims(revoked).get("jti").asText();
        long expiresAt = Browser.claims(revoked).get("exp").asLong() * 1000;
        apply(blueNode, environment.secrets().switchyardSecret(), Sealing.batch(ClusterName.GREEN, "26.6.4", List.of(), List.of(), null,
                List.of(new TokenRevoke(revokedId, expiresAt)), null, null));
        Browser onGreen = new Browser(environment.publicUrl(), greenNode.baseUrl());
        assertFalse(new Browser(environment.publicUrl(), blueNode.baseUrl()).active(revoked, clientSecret), "the token on BLUE");
        assertTrue(onGreen.active(revoked, clientSecret), "the token on GREEN before the resync");

        String body = "{\"revokedTokens\":[{\"id\":\"" + revokedId + "\",\"expiresAt\":" + expiresAt + "},{\"id\":\""
                + Browser.claims(kept).get("jti").asText() + "\",\"expiresAt\":" + expiresAt + "}]}";
        HttpResponse<String> response = blueNode.admin().send("POST", RESYNC, body);
        assertEquals(202, response.statusCode(), response.body());
        awaitDelivered();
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
        awaitDelivered();
        int now = (int) (System.currentTimeMillis() / 1000);
        String signedOut = UUID.randomUUID().toString();
        String offline = UUID.randomUUID().toString();
        List<SessionSync> leftovers = List.of(
                leftover(signedOut, user, now, null, SwitchyardEnvironment.CLIENT_ID),
                leftover(offline, user, now, Boolean.TRUE, SwitchyardEnvironment.CLIENT_ID),
                // R-APL-16: the batch lists the client sessions of sid, so it keeps the one of the login
                leftover(sid, user, now, null, "account", SwitchyardEnvironment.CLIENT_ID));
        assertEquals(204, apply(greenNode, environment.secrets().switchyardSecret(), Sealing.batch(ClusterName.BLUE, "26.6.4", List.of(user.id()),
                List.of(signedOut, offline, sid), null, List.copyOf(leftovers), null, null)).statusCode());
        assertNotNull(session(greenNode, user.id(), signedOut), "the session left by the lost sign-out");
        assertNotNull(offlineSession(greenNode, user.id(), offline), "the offline session left by the lost sign-out");
        assertEquals(List.of("account", SwitchyardEnvironment.CLIENT_ID), clients(greenNode, user.id(), sid), "the client session left by the lost revocation");

        HttpResponse<String> response = blueNode.admin().send("POST", RESYNC, "{\"users\":[\"" + user.id() + "\"]}");
        assertEquals(202, response.statusCode(), response.body());
        awaitDelivered();
        assertNull(session(greenNode, user.id(), signedOut), "the resync removes the online session BLUE does not have");
        assertNull(offlineSession(greenNode, user.id(), offline), "the resync removes the offline session BLUE does not have");
        assertEquals(clients(blueNode, user.id(), sid), clients(greenNode, user.id(), sid), "the resync removes the client session BLUE does not have");
    }

    private static SessionSync leftover(String sid, TestUser user, int now, Boolean offline, String... clientIds) {
        return new SessionSync(sid, user.id(), user.username(), "127.0.0.1", "openid-connect", false, now, now, "LOGGED_IN", Map.of(),
                Arrays.stream(clientIds).map(clientId -> new ClientSessionSnapshot(clientId, null, null, now, now, Map.of())).toList(), offline);
    }

    // R-RSY-1, R-RSY-2, D-383: the resync records its entries without waiting for the controller, and the outbox sends them once it runs
    @Test
    void resyncIsRecordedWhileTheControllerStallsAndSentOnceItRuns() {
        KeycloakNode blueNode = environment.blueNode();
        KeycloakNode greenNode = environment.greenNode();
        TestUser user = createUser(blueNode);
        awaitDelivered();
        String path = REALM_PATH + "/users/" + user.id();
        apply(greenNode, environment.secrets().switchyardSecret(), Sealing.batch(ClusterName.BLUE, "26.6.4", List.of(user.id()), List.of(), null,
                List.of(new UserUpsert(user.id(), null, null, null, "Stale", null, null, null, null, null, null, null, null, null, null, null, null,
                        null, null, null, null, null)), null, null));
        assertEquals("Stale", greenNode.admin().get(path).get("firstName").asText());

        environment.proxy().pause();
        try {
            HttpResponse<String> response = blueNode.admin().send("POST", RESYNC, "{\"users\":[\"" + user.id() + "\"]}");
            assertEquals(202, response.statusCode(), response.body());
            // the user and its USER_SESSIONS
            assertTrue(response.body().contains("\"recorded\":2"), response.body());
        } finally {
            environment.proxy().unpause();
            environment.proxy().awaitClockAgreement();
        }
        awaitDelivered();

        assertEquals("Test", greenNode.admin().get(path).get("firstName").asText(), "the outbox sends the recorded resync once the controller runs");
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
        // from 26.8.2, Keycloak refuses a token without the Admin API's audience and scope as unauthenticated (CVE-2026-19688)
        int refused = E2eSettings.atLeast(E2eSettings.load().blueVersion(), "26.8.2") ? 401 : 403;
        try (HttpClient http = HttpClient.newHttpClient()) {
            assertEquals(refused, http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
        }
    }

    // R-RSY-8, D-228, R-RSY-3: the proxy's endpoint for parked keys, next to apply and behind the shared secret; outside a resync of parked keys,
    // which SpillIT runs, the controller refuses its batch
    @Test
    void theProxysEndpointNeedsTheSharedSecretAndARunningParkedKeyResync() {
        KeycloakNode blueNode = environment.blueNode();
        KeycloakNode greenNode = environment.greenNode();
        TestUser user = createUser(blueNode);
        awaitDelivered();
        String path = REALM_PATH + "/users/" + user.id();
        apply(greenNode, environment.secrets().switchyardSecret(), Sealing.batch(ClusterName.BLUE, "26.6.4", List.of(user.id()), List.of(), null,
                List.of(new UserUpsert(user.id(), null, null, null, "Stale", null, null, null, null, null, null, null, null, null, null, null, null,
                        null, null, null, null, null)), null, null));
        assertEquals("Stale", greenNode.admin().get(path).get("firstName").asText());

        String body = "{\"users\":[\"" + user.id() + "\"]}";
        assertEquals(401, proxyResync(blueNode, "wrong-secret", body).statusCode());
        HttpResponse<String> response = proxyResync(blueNode, environment.secrets().switchyardSecret(), body);
        assertEquals(409, response.statusCode(), response.body());
        assertTrue(response.body().contains("RESYNC_WRONG_MODE"), response.body());
        assertEquals("Stale", greenNode.admin().get(path).get("firstName").asText());

        assertEquals(202, blueNode.admin().send("POST", RESYNC, body).statusCode(), "the administrator's resync");
        awaitDelivered();
        assertEquals("Test", greenNode.admin().get(path).get("firstName").asText());

        String users = IntStream.range(0, 101).mapToObj(i -> "\"u" + i + "\"").collect(Collectors.joining(","));
        HttpResponse<String> tooMany = proxyResync(blueNode, environment.secrets().switchyardSecret(), "{\"users\":[" + users + "]}");
        assertEquals(400, tooMany.statusCode(), tooMany.body());
        assertTrue(tooMany.body().contains("\"too_many\"") && tooMany.body().contains("\"maxEntries\":100"), tooMany.body());
    }

    private static HttpResponse<String> proxyResync(KeycloakNode node, String secret, String body) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(node.baseUrl() + "/realms/" + SwitchyardEnvironment.REALM + "/switchyard/resync"))
                .header("Authorization", "Bearer " + secret)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        try (HttpClient http = HttpClient.newHttpClient()) {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
