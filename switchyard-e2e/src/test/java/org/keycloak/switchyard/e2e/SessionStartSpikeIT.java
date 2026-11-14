// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Spike for D-7 (T-3): a session copied through the persister keeps its start time, and the source's refresh token works on the
 * target. T-6 removes this test and keeps the start time check in {@code ApplyIT}.
 */
class SessionStartSpikeIT {

    private static final String PUBLIC_URL = "http://switchyard.test:8080";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private static SwitchyardEnvironment environment;

    @BeforeAll
    static void start() {
        environment = SwitchyardEnvironment.start(PUBLIC_URL);
        environment.cloneOldDatabase();
        environment.startNew();
    }

    @AfterAll
    static void stop() {
        if (environment != null) {
            environment.close();
        }
    }

    @Test
    void oldToNew() {
        copyAndRefresh(environment.oldNode(), environment.newNode());
    }

    @Test
    void newToOld() {
        copyAndRefresh(environment.newNode(), environment.oldNode());
    }

    private void copyAndRefresh(KeycloakNode source, KeycloakNode target) {
        Secrets secrets = environment.secrets();
        JsonNode tokens = new Browser(PUBLIC_URL, source.baseUrl()).login(SwitchyardEnvironment.USERNAME, secrets.userPassword(), secrets.clientSecret());
        String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();

        JsonNode exported = spike(source, "GET", sid, null);
        int started = exported.get("session").get("started").asInt();
        // Copy at least three seconds later, so a start time set on the target would differ from the original.
        Await.until(Duration.ofSeconds(10), "three seconds after the session start",
                () -> System.currentTimeMillis() / 1000 >= started + 3);
        spike(target, "POST", null, exported.get("session").toString());

        JsonNode copied = spike(target, "GET", sid, null);
        assertEquals(started, copied.get("session").get("started").asInt(), "user session start time on " + target.name());
        assertEquals(exported.get("clientSessionStarted"), copied.get("clientSessionStarted"), "client session start times on " + target.name());

        JsonNode refreshed = new Browser(PUBLIC_URL, target.baseUrl()).refresh(tokens.get("refresh_token").asText(), secrets.clientSecret());
        assertEquals(sid, Browser.claims(refreshed.get("refresh_token").asText()).get("sid").asText());
    }

    private static JsonNode spike(KeycloakNode node, String method, String sessionId, String body) {
        String url = node.baseUrl() + "/realms/" + SwitchyardEnvironment.REALM + "/switchyard-spike/sessions" + (sessionId == null ? "" : "/" + sessionId);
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
