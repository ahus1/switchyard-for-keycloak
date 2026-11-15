// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.TIMEOUT;
import static org.keycloak.switchyard.e2e.SharedEnvironment.apply;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitNoBacklog;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SwitchyardBatch;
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
