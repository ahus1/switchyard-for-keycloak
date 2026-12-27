// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.TIMEOUT;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * The default continuation scenario of 031 (R-TST-31): a change that {@code BLUE} committed but could not send, and the changes the controller
 * accepted and then lost on a restart, reach {@code GREEN} once it starts, so the same session refreshes after a switch and after the rollback.
 */
class RecoveryIT {

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    @Test
    void workCommittedOrAcceptedBeforeAFailureReachesTheCloneAndTheSessionContinues() {
        ProxyNode proxy = environment.proxy();
        ControllerNode controller = environment.controller();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(environment.blueNode());
        Browser browser = new Browser(proxy.publicUrl(), proxy.publicUrl());
        JsonNode tokens = browser.login(user.username(), user.password(), clientSecret);
        String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
        awaitDelivered();
        String owner = "user:" + user.id();

        environment.stopGreen();
        try {
            // the source commits while the controller does not answer, so the change waits in its outbox unsent
            controller.pause();
            try {
                ObjectNode representation = (ObjectNode) environment.blueNode().admin().get(REALM_PATH + "/users/" + user.id());
                representation.put("firstName", "Recovered");
                environment.blueNode().admin().put(REALM_PATH + "/users/" + user.id(), representation);
                assertEquals("PENDING", dispatchState(owner), "the change waits in BLUE's outbox");
            } finally {
                controller.unpause();
            }
            Await.until(TIMEOUT, "the controller accepts the change", () -> "QUEUED".equals(dispatchState(owner)));
            tokens = browser.refresh(tokens.get("refresh_token").asText(), clientSecret);
            Await.until(TIMEOUT, "the controller accepts the refresh", () -> "QUEUED".equals(dispatchState("session:" + sid)));
            String lost = incarnation(owner);

            // the restart loses the queue; BLUE learns the new queue from its node report and sends again
            controller = environment.restartController();
            Await.until(TIMEOUT, "BLUE sends the change to the new queue", () -> "QUEUED".equals(dispatchState(owner))
                    && !lost.equals(incarnation(owner)));
            assertNotEquals(lost, incarnation("session:" + sid), "the refresh went to the new queue too");
        } finally {
            environment.startStoppedGreen();
        }

        KeycloakNode green = environment.greenNode();
        Await.until(TIMEOUT, "GREEN has the change", () -> "Recovered".equals(green.admin().get(REALM_PATH + "/users/" + user.id())
                .path("firstName").asText()));
        Await.until(TIMEOUT, "GREEN has the session", () -> session(green, user.id(), sid) != null);
        awaitDelivered();

        controller.cutover("GREEN");
        try {
            tokens = browser.refresh(tokens.get("refresh_token").asText(), clientSecret);
            assertEquals(sid, Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText(), "the same session on GREEN");
            awaitDelivered();
        } finally {
            controller.cutover("BLUE");
        }
        tokens = browser.refresh(tokens.get("refresh_token").asText(), clientSecret);
        assertEquals(sid, Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText(), "the same session after the rollback");
        assertNotNull(session(environment.blueNode(), user.id(), sid));
    }

    // the state of the newest group of BLUE's outbox entries for an owner, or an empty string without one
    private static String dispatchState(String owner) {
        return newestGroup(owner, "d.state");
    }

    private static String incarnation(String owner) {
        return newestGroup(owner, "coalesce(d.incarnation, '')");
    }

    private static String newestGroup(String owner, String column) {
        return environment.queryBlueDatabase("SELECT " + column + " FROM switchyard_dispatch d JOIN switchyard_outbox o ON o.group_id = d.group_id"
                + " AND o.source_cluster = d.source_cluster WHERE o.source_cluster = 'BLUE' AND o.owner_key = '" + owner
                + "' ORDER BY o.created_at DESC LIMIT 1").strip();
    }
}
