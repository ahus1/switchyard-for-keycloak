// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.TIMEOUT;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * A full queue of the controller end to end (R-TST-54): with the spill off and a memory size of {@code 16K}, the queue toward {@code GREEN} fills while the
 * proxy cannot reach {@code GREEN}; the status shows it refusing, {@code BLUE}'s outbox keeps its changes past its maximum retry time without uploading them
 * again, and once {@code GREEN} is back everything arrives.
 * Only a running controller and extension show that the gate, the check route and the calls of outcomes close and reopen the loop; the rest are unit tests.
 * <p>
 * Only the Maven profile {@code extended} runs it (D-50).
 */
class QueueFullIT {

    private static final int MAX_SIGN_INS = 300;
    private static final String MAX_RETRY_TIME = "10s";
    private static final long REFUSING_MILLIS = 15_000;
    private static final Pattern PERIOD_START = Pattern.compile("The queue for GREEN is full");

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(() -> environment == null ? "no environment" : environment.diagnostics());

    @BeforeAll
    static void start() {
        environment = SwitchyardEnvironment.startWithRelayToGreen(Map.of("SWITCHYARD_QUEUE_MEMORY_SIZE", "16K", "SWITCHYARD_QUEUE_SPILL_DIRECTORY", ""),
                Map.of("KC_SPI_EVENTS_LISTENER__SWITCHYARD__OUTBOX_MAX_RETRY_TIME", MAX_RETRY_TIME));
        environment.cloneBlueDatabase();
        environment.startGreen();
        awaitDelivered(environment);
    }

    @AfterAll
    static void stop() {
        if (environment != null) {
            environment.close();
        }
    }

    @Test
    void theOutboxKeepsTheChangesWhileTheQueueRefusesAndSendsThemOnceItHasRoom() throws InterruptedException {
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        ControllerNode controller = environment.controller();
        String clientSecret = environment.secrets().clientSecret();
        TestUser signingIn = createUser(blue);
        awaitDelivered(environment);

        // 1. the queue toward GREEN fills while the proxy cannot reach GREEN, and the status shows it refusing
        environment.relayToGreen(false);
        Await.until(TIMEOUT, "the proxy counts GREEN as not ready", () -> !green(controller).get("ready").asBoolean());
        List<String> sids = new ArrayList<>();
        while (!"REFUSING".equals(green(controller).get("admission").asText())) {
            assertTrue(sids.size() < MAX_SIGN_INS, "GREEN's queue refuses after " + MAX_SIGN_INS + " sign-ins: " + green(controller));
            sids.add(sign(signingIn, clientSecret));
        }
        JsonNode refusing = green(controller);
        assertTrue(refusing.has("refusingSince"), refusing.toString());
        assertTrue(refusing.has("lastRefusal"), refusing.toString());
        assertTrue(codes(refusing).contains("QUEUE_FULL"), refusing.toString());
        assertFalse(refusing.get("spill").get("spilling").asBoolean(), "the controller does not spill without a directory: " + refusing);

        // 2. further changes stay in BLUE's outbox past its maximum retry time, and BLUE uploads none of them while the queue stays full
        Thread.sleep(2_000);
        long rejected = green(controller).get("rejected").asLong();
        TestUser created = createUser(blue);
        for (int i = 0; i < 5; i++) {
            sids.add(sign(signingIn, clientSecret));
        }
        Thread.sleep(REFUSING_MILLIS);
        JsonNode stillRefusing = green(controller);
        assertEquals("REFUSING", stillRefusing.get("admission").asText(), stillRefusing.toString());
        assertEquals(rejected, stillRefusing.get("rejected").asLong(), "BLUE uploads no batch while the queue refuses: " + stillRefusing);
        JsonNode outbox = blue.admin().get(REALM_PATH + "/switchyard/outbox");
        assertFalse(outbox.get("pending").isEmpty(), "BLUE's outbox keeps the changes: " + outbox);
        assertTrue(outbox.get("deadLetters").isEmpty(), "no dead letter after the maximum retry time of " + MAX_RETRY_TIME + ": " + outbox);
        assertEquals(1, PERIOD_START.matcher(controller.logs()).results().count(), "one line for the period of refusals");

        // 3. once GREEN is back, the queue drains, accepts again, and everything arrives
        environment.relayToGreen(true);
        awaitDelivered(environment);
        JsonNode accepting = green(controller);
        assertEquals("ACCEPTING", accepting.get("admission").asText(), accepting.toString());
        assertFalse(codes(accepting).contains("QUEUE_FULL"), accepting.toString());
        assertEquals("KNOWN", accepting.get("rates").get("state").asText(), accepting.toString());
        assertTrue(accepting.get("rates").get("deliveredPerSecond").asDouble() > 0, "the rates show the delivery: " + accepting);
        assertNotNull(green.admin().get(REALM_PATH + "/users/" + created.id()), "the user created while the queue refused, on GREEN");
        for (String sid : sids) {
            assertNotNull(session(green, signingIn.id(), sid), "a session of a sign-in while the queue filled or refused, on GREEN: " + sid);
        }
        for (KeycloakNode node : List.of(blue, green)) {
            assertTrue(node.admin().get(REALM_PATH + "/switchyard/outbox").get("deadLetters").isEmpty(), "no dead letters on " + node.name());
        }
    }

    private static String sign(TestUser user, String clientSecret) {
        JsonNode tokens = new Browser(environment.publicUrl(), environment.publicUrl()).login(user.username(), user.password(), clientSecret);
        return Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
    }

    private static JsonNode green(ControllerNode controller) {
        return controller.status().get("targets").get("GREEN");
    }

    private static List<String> codes(JsonNode target) {
        List<String> codes = new ArrayList<>();
        target.get("codes").forEach(code -> codes.add(code.asText()));
        return codes;
    }
}
