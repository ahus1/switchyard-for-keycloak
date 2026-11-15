// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.accepted;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitNoBacklog;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * Capture and dispatch of the SPI (T-7), observed through the proxy's status and the state of the other cluster (D-12).
 * Dispatch is synchronous, so the proxy has accepted a batch when the request that produced it returns.
 */
class CaptureIT {

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    @Test
    void loginRefreshAndLogoutAreCaptured() {
        KeycloakNode blueNode = environment.blueNode();
        KeycloakNode greenNode = environment.greenNode();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(blueNode);
        Browser browser = new Browser(environment.publicUrl(), blueNode.baseUrl());

        long before = accepted("GREEN");
        JsonNode tokens = browser.login(user.username(), user.password(), clientSecret);
        assertEquals(2, accepted("GREEN") - before, "one batch each for LOGIN and CODE_TO_TOKEN when the login completes");
        String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
        awaitNoBacklog();
        JsonNode copied = greenNode.admin().get(REALM_PATH + "/users/" + user.id());
        assertNotNull(copied, "the user on GREEN");
        JsonNode original = blueNode.admin().get(REALM_PATH + "/users/" + user.id());
        for (String field : List.of("username", "email", "firstName", "lastName", "enabled", "emailVerified", "createdTimestamp")) {
            assertEquals(original.get(field), copied.get(field), field);
        }
        assertEquals(realmRoles(blueNode, user.id()), realmRoles(greenNode, user.id()));
        JsonNode source = session(blueNode, user.id(), sid);
        JsonNode copiedSession = session(greenNode, user.id(), sid);
        assertNotNull(copiedSession, "the session on GREEN with the same ID");
        assertEquals(source.get("start"), copiedSession.get("start"));
        assertEquals(source.get("clients"), copiedSession.get("clients"));

        before = accepted("GREEN");
        JsonNode refreshed = browser.refresh(tokens.get("refresh_token").asText(), clientSecret);
        assertEquals(1, accepted("GREEN") - before, "refresh");

        before = accepted("GREEN");
        browser.logout(refreshed.get("refresh_token").asText(), clientSecret);
        assertEquals(1, accepted("GREEN") - before, "logout");
        awaitNoBacklog();
        assertNull(session(greenNode, user.id(), sid), "the session is gone from GREEN");
    }

    @Test
    void capturedPasswordLogsTheUserInOnTheOtherCluster() {
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(environment.blueNode());
        assertTrue(passwordCredential(user).contains("argon2"), "BLUE's default hash");
        new Browser(environment.publicUrl(), environment.blueNode().baseUrl()).login(user.username(), user.password(), clientSecret);
        awaitNoBacklog();

        long before = accepted("BLUE");
        new Browser(environment.publicUrl(), environment.greenNode().baseUrl()).login(user.username(), user.password(), clientSecret);

        assertEquals(2, accepted("BLUE") - before, "a user that an apply created is captured on GREEN like any other");
        awaitNoBacklog();
    }

    @Test
    void stalledProxyNeitherDelaysNorFailsTheLogin() {
        Secrets secrets = environment.secrets();
        TestUser user = createUser(environment.blueNode());
        Duration elapsed;
        environment.proxy().pause();
        try {
            long started = System.nanoTime();
            new Browser(environment.publicUrl(), environment.blueNode().baseUrl()).login(user.username(), user.password(), secrets.clientSecret());
            elapsed = Duration.ofNanos(System.nanoTime() - started);
        } finally {
            environment.proxy().unpause();
        }
        assertTrue(elapsed.compareTo(Duration.ofSeconds(6)) < 0, "two dispatches of at most 2 s each, took " + elapsed);
        awaitNoBacklog();

        String logs = environment.blueNode().logs();
        assertTrue(logs.contains("Dispatch failed for batch"), "one WARN per failed dispatch");
        String[] credential = passwordCredential(user).split("\\|", 2);
        for (String secret : List.of(secrets.switchyardSecret(), user.password(), credential[0], credential[1])) {
            assertFalse(logs.contains(secret), "a secret in the log of BLUE");
        }
    }

    @Test
    void concurrentRefreshesLeaveTheLatestStateOnTheOtherCluster() throws Exception {
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(environment.blueNode());
        String refreshToken = new Browser(environment.publicUrl(), environment.blueNode().baseUrl())
                .login(user.username(), user.password(), clientSecret).get("refresh_token").asText();
        String sid = Browser.claims(refreshToken).get("sid").asText();
        long before = accepted("GREEN");

        int refreshes = 8;
        try (ExecutorService executor = Executors.newFixedThreadPool(refreshes)) {
            List<Future<JsonNode>> results = new ArrayList<>();
            for (int i = 0; i < refreshes; i++) {
                results.add(executor.submit(() -> new Browser(environment.publicUrl(), environment.blueNode().baseUrl()).refresh(refreshToken, clientSecret)));
            }
            for (Future<JsonNode> result : results) {
                result.get();
            }
        }

        assertEquals(refreshes, accepted("GREEN") - before);
        awaitNoBacklog();
        assertEquals(session(environment.blueNode(), user.id(), sid).get("lastAccess"), session(environment.greenNode(), user.id(), sid).get("lastAccess"));
    }

    /** The password credential of a user in the {@code BLUE} database, as {@code secret_data|credential_data}. */
    private static String passwordCredential(TestUser user) {
        return environment.queryBlueDatabase("SELECT secret_data, credential_data FROM credential WHERE type = 'password' AND user_id = '" + user.id() + "'").strip();
    }

    private static List<String> realmRoles(KeycloakNode node, String userId) {
        List<String> names = new ArrayList<>();
        node.admin().get(REALM_PATH + "/users/" + userId + "/role-mappings/realm").forEach(role -> names.add(role.get("name").asText()));
        return names.stream().sorted().toList();
    }
}
