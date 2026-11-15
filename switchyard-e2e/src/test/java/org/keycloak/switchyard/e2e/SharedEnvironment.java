// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * The one environment of the test JVM, with the proxy in mode {@code BLUE} and both clusters running (D-12).
 * <p>
 * Tests create their own users and sessions, so they don't depend on each other.
 * A test that stops or replaces {@code GREEN}, shifts a clock or changes the mode restores this state before it ends.
 */
final class SharedEnvironment {

    static final Duration TIMEOUT = Duration.ofMinutes(2);
    static final String REALM_PATH = "/" + SwitchyardEnvironment.REALM;

    /** A user created by a test, with a password and the realm role {@code switchyard-user}. */
    record TestUser(String id, String username, String password) {
    }

    private static SwitchyardEnvironment environment;
    private static RuntimeException failure;

    private SharedEnvironment() {
    }

    static synchronized SwitchyardEnvironment get() {
        if (failure != null) {
            throw new IllegalStateException("The shared environment failed to start", failure);
        }
        if (environment == null) {
            try {
                SwitchyardEnvironment started = SwitchyardEnvironment.startWithProxy();
                Runtime.getRuntime().addShutdownHook(new Thread(started::close));
                started.cloneBlueDatabase();
                started.startGreen();
                environment = started;
            } catch (RuntimeException e) {
                failure = e;
                throw e;
            }
        }
        return environment;
    }

    static synchronized String diagnostics() {
        return environment == null ? "no environment" : environment.diagnostics();
    }

    static TestUser createUser(KeycloakNode node) {
        String username = "user-" + UUID.randomUUID();
        String password = "pw-" + UUID.randomUUID();
        String id = node.admin().create(REALM_PATH + "/users", Map.of("username", username, "enabled", true, "email", username + "@example.org",
                "firstName", "Test", "lastName", "User", "credentials", List.of(Map.of("type", "password", "value", password, "temporary", false))));
        JsonNode role = node.admin().get(REALM_PATH + "/roles/switchyard-user");
        node.admin().post(REALM_PATH + "/users/" + id + "/role-mappings/realm", List.of(role));
        return new TestUser(id, username, password);
    }

    /** All batches the proxy accepted for a target so far, whatever their state. */
    static long accepted(String target) {
        JsonNode stats = environment.proxy().status().get("targets").get(target);
        return stats.get("pending").asLong() + stats.get("inFlight").asLong() + stats.get("delivered").asLong() + stats.get("failed").asLong();
    }

    /** Waits until both clusters are ready and the proxy has no pending or in-flight batches. */
    static void awaitNoBacklog() {
        Await.until(TIMEOUT, "no pending or in-flight batches", () -> {
            JsonNode targets = environment.proxy().status().get("targets");
            for (String target : new String[] {"BLUE", "GREEN"}) {
                JsonNode stats = targets.get(target);
                if (!stats.get("ready").asBoolean() || stats.get("pending").asLong() != 0 || stats.get("inFlight").asLong() != 0) {
                    return false;
                }
            }
            return true;
        });
    }

    /** The user session with the given ID on a node, or {@code null}. */
    static JsonNode session(KeycloakNode node, String userId, String sid) {
        JsonNode sessions = node.admin().get(REALM_PATH + "/users/" + userId + "/sessions");
        if (sessions == null) {
            return null;
        }
        for (JsonNode session : sessions) {
            if (session.get("id").asText().equals(sid)) {
                return session;
            }
        }
        return null;
    }
}
