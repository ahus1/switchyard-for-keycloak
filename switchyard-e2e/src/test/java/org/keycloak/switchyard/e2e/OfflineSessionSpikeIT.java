// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitNoBacklog;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * Spike for the offline form of {@code SessionWriter} (T-20): an offline session copied through the persister keeps its ID and start
 * times, and the source's offline token refreshes on the target. T-25 removes this test.
 */
class OfflineSessionSpikeIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    @AfterEach
    void resetClocks() {
        environment.blueNode().setTimeOffset(0);
        environment.greenNode().setTimeOffset(0);
    }

    @Test
    void blueToGreen() {
        copyAndRefresh(environment.blueNode(), environment.greenNode());
    }

    @Test
    void greenToBlue() {
        copyAndRefresh(environment.greenNode(), environment.blueNode());
    }

    private void copyAndRefresh(KeycloakNode source, KeycloakNode target) {
        Secrets secrets = environment.secrets();
        TestUser user = createUser(source);
        JsonNode tokens = new Browser(environment.publicUrl(), source.baseUrl()).scope("openid offline_access")
                .login(user.username(), user.password(), secrets.clientSecret());
        JsonNode refreshClaims = Browser.claims(tokens.get("refresh_token").asText());
        assertEquals("Offline", refreshClaims.get("typ").asText());
        String sid = refreshClaims.get("sid").asText();
        // The proxy copies the user and the online session; offline sessions are not captured yet.
        awaitNoBacklog();
        assertNotNull(session(target, user.id(), sid), "online session on " + target.name());
        assertNull(spike(target, "GET", sid, null), "no offline session on " + target.name() + " before the copy");

        JsonNode exported = spike(source, "GET", sid, null);
        assertEquals(1, exported.get("clientSessions").size(), "client sessions of the offline session on " + source.name());
        // The target's clock runs a minute ahead, so a start time or timestamp set by the target would differ from the original (D-11).
        target.setTimeOffset(60);
        spike(target, "POST", null, exported.toString());
        spike(target, "POST", null, exported.toString());

        JsonNode copied = spike(target, "GET", sid, null);
        assertEquals(exported, copied, "offline session on " + target.name());

        JsonNode refreshed = new Browser(environment.publicUrl(), target.baseUrl()).refresh(tokens.get("refresh_token").asText(), secrets.clientSecret());
        JsonNode refreshedClaims = Browser.claims(refreshed.get("refresh_token").asText());
        assertEquals(sid, refreshedClaims.get("sid").asText());
        assertEquals("Offline", refreshedClaims.get("typ").asText());
    }

    /** Calls the spike resource; a {@code GET} of an absent session returns {@code null}. */
    private static JsonNode spike(KeycloakNode node, String method, String sessionId, String body) {
        String url = node.baseUrl() + "/realms/" + SwitchyardEnvironment.REALM + "/switchyard-spike/offline-sessions" + (sessionId == null ? "" : "/" + sessionId);
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
                .header("Authorization", "Bearer " + environment.secrets().switchyardSecret())
                .timeout(Duration.ofSeconds(30));
        if (body == null) {
            request.GET();
        } else {
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        }
        try {
            HttpResponse<String> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (body == null && response.statusCode() == 404) {
                return null;
            }
            if (response.statusCode() / 100 != 2) {
                throw new IllegalStateException(method + " " + url + " returned " + response.statusCode() + ": " + response.body());
            }
            return response.body().isEmpty() ? null : MAPPER.readTree(response.body());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
