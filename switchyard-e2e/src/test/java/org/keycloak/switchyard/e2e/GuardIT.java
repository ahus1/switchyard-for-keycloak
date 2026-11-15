// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitNoBacklog;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.holdInDatabase;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * The race guard on one node, with the user's row held from the test the way another node's guard holds it
 * (R-SPI-28 … R-SPI-31, T-45).
 * The SPI's dispatch timeout in this environment is {@code 2s}.
 */
class GuardIT {

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    @Test
    void lockReleasedBeforeTheTimeoutSendsTheBatchGuardedAfterRetries() {
        KeycloakNode blue = environment.blueNode();
        TestUser user = createUser(blue);
        awaitNoBacklog();

        CompletableFuture<String> lock = holdUser(user, "1.1");
        String sid;
        try {
            sid = login(blue, user);
        } finally {
            lock.join();
        }
        awaitNoBacklog();

        List<String> lines = guardLines(blue, user);
        assertTrue(lines.stream().anyMatch(line -> line.contains("Guard attempt")), "a failed attempt: " + lines);
        assertTrue(lines.stream().anyMatch(line -> line.contains("Guard locked users")), "the lock after the release: " + lines);
        assertFalse(lines.stream().anyMatch(line -> line.contains("Guard timed out")), "no unguarded send: " + lines);
        assertNotNull(session(environment.greenNode(), user.id(), sid), "the session on GREEN");
    }

    @Test
    void lockHeldPastTheTimeoutSendsTheBatchUnguardedWithAWarning() {
        KeycloakNode blue = environment.blueNode();
        TestUser user = createUser(blue);
        awaitNoBacklog();

        CompletableFuture<String> lock = holdUser(user, "4.1");
        String sid;
        try {
            sid = login(blue, user);
        } finally {
            lock.join();
        }
        awaitNoBacklog();

        List<String> warnings = guardLines(blue, user).stream().filter(line -> line.contains("Guard timed out")).toList();
        assertFalse(warnings.isEmpty(), "the WARN line of the unguarded send");
        assertTrue(warnings.stream().allMatch(line -> line.contains("WARN") && line.contains("to resync, send {\"users\":[\"" + user.id() + "\"")),
                "the WARN line names the resync request: " + warnings);
        assertNotNull(session(environment.greenNode(), user.id(), sid), "the unguarded batch reaches GREEN");
    }

    // FOR NO KEY UPDATE conflicts with the guard's lock, but not with the inserts that reference the user
    private static CompletableFuture<String> holdUser(TestUser user, String seconds) {
        return holdInDatabase(environment::queryBlueDatabase,
                "SELECT 1 FROM user_entity WHERE id = '" + user.id() + "' FOR NO KEY UPDATE", seconds);
    }

    private static String login(KeycloakNode node, TestUser user) {
        String refreshToken = new Browser(environment.publicUrl(), node.baseUrl())
                .login(user.username(), user.password(), environment.secrets().clientSecret()).get("refresh_token").asText();
        return Browser.claims(refreshToken).get("sid").asText();
    }

    private static List<String> guardLines(KeycloakNode node, TestUser user) {
        return node.logs().lines().filter(line -> line.contains("Guard") && line.contains(user.id())).toList();
    }
}
