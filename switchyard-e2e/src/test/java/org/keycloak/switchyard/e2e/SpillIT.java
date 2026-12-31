// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.TIMEOUT;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.images.builder.Transferable;

/**
 * A spill of the unserved cluster's queue end to end (R-TST-8, A-76): the proxy, with a memory size of {@code 16K}, reaches {@code GREEN} through a relay
 * that the test cuts, so {@code GREEN} keeps running and accepts writes past the proxy while it is behind its spill (D-231): those that cross no change of
 * {@code BLUE} reach {@code BLUE} at once, and a crossing update waits until {@code BLUE}'s change arrived from the spill (R-TST-50, R-TST-51).
 * An unreadable spill stops only its queue until a controlled restart, after which the sources send their changes again (R-TST-47).
 * <p>
 * Only the Maven profile {@code extended} runs it (D-50).
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SpillIT {

    private static final int MAX_SIGN_INS = 300;
    private static final String DEVICE_CLIENT = "switchyard-device";
    private static final String SPILL_DIRECTORY = "/tmp/spill";
    private static final Pattern GREEN_SEGMENT = Pattern.compile("spill-GREEN-(\\d+)\\.seg");

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(() -> environment == null ? "no environment" : environment.diagnostics());

    @BeforeAll
    static void start() {
        environment = SwitchyardEnvironment.startWithRelayToGreen(Map.of("SWITCHYARD_QUEUE_MEMORY_SIZE", "16K", "SWITCHYARD_QUEUE_SPILL_DIRECTORY", SPILL_DIRECTORY));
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
    @Order(1)
    void anUnreadableSpillStopsOnlyItsQueueUntilARestartAfterWhichTheSourcesSendTheirChangesAgain() {
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        ControllerNode controller = environment.controller();
        String clientSecret = environment.secrets().clientSecret();
        TestUser signingIn = createUser(blue);
        TestUser deleted = createUser(blue);
        awaitDelivered(environment);

        // 1. GREEN's queue spills while the relay is cut
        environment.relayToGreen(false);
        Await.until(TIMEOUT, "the proxy counts GREEN as not ready", () -> !green(controller).get("ready").asBoolean());
        List<String> spilledSids = new ArrayList<>();
        while (!spill(controller).get("spilling").asBoolean()) {
            assertTrue(spilledSids.size() < MAX_SIGN_INS, "GREEN's queue spills after " + MAX_SIGN_INS + " sign-ins: " + spill(controller));
            spilledSids.add(sid(new Browser(environment.publicUrl(), environment.publicUrl()).login(signingIn.username(), signingIn.password(), clientSecret)));
        }
        String incarnations = outstandingIncarnations();

        // 2. the spill becomes unreadable, and GREEN reads it back once the relay returns
        corruptOldestGreenSegment(controller.container());
        environment.relayToGreen(true);
        Await.until(TIMEOUT, "the proxy latches a fault on GREEN's spill", () -> spill(controller).has("fault"));
        JsonNode fault = spill(controller).get("fault");
        assertTrue(fault.get("unreadBatches").asLong() > 0, fault.toString());
        assertTrue(controller.logs().contains("The spill of cluster GREEN cannot be read"), "the fault's log line");
        assertTrue(controller.logs().contains("then restart the controller"), "the log line names the remedy");

        // 3. a switch is refused, even a forced one, while the opposite queue still delivers and no ID changes on its own
        HttpResponse<String> cutover = controller.requestCutover("GREEN");
        assertEquals(409, cutover.statusCode(), cutover.body());
        assertTrue(cutover.body().contains("SPILL_FAULT"), cutover.body());
        HttpResponse<String> forced = controller.requestForcedCutover("GREEN");
        assertEquals(409, forced.statusCode(), forced.body());
        assertTrue(forced.body().contains("SPILL_FAULT"), forced.body());
        green.admin().delete(REALM_PATH + "/users/" + deleted.id());
        Await.until(TIMEOUT, "BLUE applies the delete that GREEN forwarded", () -> blue.admin().get(REALM_PATH + "/users/" + deleted.id()) == null);
        assertEquals("BLUE", controller.status().get("mode").asText());
        assertTrue(spill(controller).has("fault"), "the fault holds until a restart: " + spill(controller));
        assertEquals(incarnations, outstandingIncarnations(), "no queue ID changes without a restart");

        // 4. a controlled restart: BLUE's outbox sends the batches of the unreadable spill again
        ControllerNode restarted = environment.restartController();
        assertTrue(environment.stoppedControllerLogs().contains("Completed the graceful shutdown of the controller role"), "the completion line");
        Await.until(TIMEOUT, "BLUE's outbox has no outstanding entry left", () -> "0".equals(environment.queryBlueDatabase("SELECT count(*) FROM switchyard_dispatch").strip()));
        awaitDelivered(environment);
        assertFalse(spill(restarted).has("fault"), spill(restarted).toString());
        for (String sid : spilledSids) {
            assertNotNull(session(green, signingIn.id(), sid), "a session of the unreadable spill on GREEN: " + sid);
        }
    }

    @Test
    @Order(2)
    void writesOfAClusterBehindItsSpillConvergeOnceItCatchesUp() {
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        ControllerNode controller = environment.controller();
        String clientSecret = environment.secrets().clientSecret();
        TestUser signingIn = createUser(blue);
        TestUser updated = createUser(blue);
        TestUser crossed = createUser(blue);
        TestUser deletedOnBoth = createUser(blue);
        TestUser signedOut = createUser(blue);
        TestUser deleted = createUser(blue);
        TestUser approving = createUser(blue);
        JsonNode device = new Browser(environment.publicUrl(), blue.baseUrl()).client(DEVICE_CLIENT).deviceAuthorization(clientSecret);
        String signedOutSid = sid(new Browser(environment.publicUrl(), environment.publicUrl()).login(signedOut.username(), signedOut.password(), clientSecret));
        awaitDelivered(environment);
        assertNotNull(session(green, signedOut.id(), signedOutSid), "the session on GREEN before the spill");
        assertNotNull(green.admin().get(REALM_PATH + "/users/" + deleted.id()), "the user on GREEN before the spill");

        // 1. GREEN is unserved in mode BLUE; with the relay cut, its batches stay in the queue until it spills
        environment.relayToGreen(false);
        Await.until(TIMEOUT, "the proxy counts GREEN as not ready", () -> !green(controller).get("ready").asBoolean());
        List<String> spilledSids = new ArrayList<>();
        while (!spill(controller).get("spilling").asBoolean()) {
            assertTrue(spilledSids.size() < MAX_SIGN_INS, "GREEN's queue spills after " + MAX_SIGN_INS + " sign-ins: " + spill(controller));
            spilledSids.add(sid(new Browser(environment.publicUrl(), environment.publicUrl()).login(signingIn.username(), signingIn.password(), clientSecret)));
        }

        // 2. changes of BLUE that wait in GREEN's spill
        String crossedPath = REALM_PATH + "/users/" + crossed.id();
        String deletedOnBothPath = REALM_PATH + "/users/" + deletedOnBoth.id();
        blue.admin().put(crossedPath, Map.of("firstName", "Serving"));
        blue.admin().put(deletedOnBothPath, Map.of("firstName", "Blue"));
        blue.admin().delete(deletedOnBothPath);

        // 3. writes on GREEN past the proxy, while GREEN is behind its spill: those that cross no change of BLUE reach BLUE at once
        String updatedPath = REALM_PATH + "/users/" + updated.id();
        ObjectNode representation = (ObjectNode) green.admin().get(updatedPath);
        representation.put("firstName", "Behind");
        green.admin().put(updatedPath, representation);
        green.admin().delete(REALM_PATH + "/sessions/" + signedOutSid);
        green.admin().delete(REALM_PATH + "/users/" + deleted.id());
        new Browser(environment.publicUrl(), green.baseUrl()).client(DEVICE_CLIENT)
                .approveDevice(device.get("verification_uri_complete").asText(), approving.username(), approving.password());
        Await.until(TIMEOUT, "BLUE applies the update, the sign-out and the delete that GREEN sent",
                () -> "Behind".equals(blue.admin().get(updatedPath).get("firstName").asText()) && session(blue, signedOut.id(), signedOutSid) == null
                        && blue.admin().get(REALM_PATH + "/users/" + deleted.id()) == null);

        // R-APL-41, R-APL-40: BLUE, which serves, refuses GREEN's crossing update and GREEN's update of the user that BLUE deleted; GREEN learns
        // of the refusals, and parks the updates, only once the controller reaches it again (R-DLV-28)
        green.admin().put(crossedPath, Map.of("firstName", "Standby"));
        green.admin().put(deletedOnBothPath, Map.of("firstName", "Green"));
        green.admin().delete(deletedOnBothPath);
        try {
            Thread.sleep(5_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        assertEquals("Serving", blue.admin().get(crossedPath).get("firstName").asText(), "the serving cluster keeps its change");

        // 4. a cutover toward a cluster whose queue spills is refused
        HttpResponse<String> cutover = controller.requestCutover("GREEN");
        assertEquals(409, cutover.statusCode(), cutover.body());
        assertTrue(cutover.body().contains("BACKLOG_SPILLED"), cutover.body());

        // 5. GREEN reads its spill back and catches up, and the changes of BLUE settle GREEN's parked groups
        environment.relayToGreen(true);
        Await.until(TIMEOUT, "GREEN has caught up with its spill", () -> !spill(controller).get("spilling").asBoolean());
        awaitDelivered(environment);

        // 6. both clusters agree
        JsonNode spill = spill(controller);
        assertFalse(spill.has("fault"), spill.toString());
        for (String sid : spilledSids) {
            assertNotNull(session(green, signingIn.id(), sid), "a session of a spilled batch on GREEN: " + sid);
        }
        for (KeycloakNode node : List.of(blue, green)) {
            assertEquals("Behind", node.admin().get(updatedPath).get("firstName").asText(), "the update on " + node.name());
            assertEquals("Serving", node.admin().get(crossedPath).get("firstName").asText(), "the serving cluster's change on " + node.name());
            assertNull(node.admin().get(deletedOnBothPath), "the user that both clusters deleted on " + node.name());
            assertNull(session(node, signedOut.id(), signedOutSid), "the signed-out session on " + node.name());
            assertNull(node.admin().get(REALM_PATH + "/users/" + deleted.id()), "the deleted user on " + node.name());
            assertTrue(node.admin().get(REALM_PATH + "/switchyard/outbox").get("deadLetters").isEmpty(), "no dead letters on " + node.name());
        }
        assertEquals("0", environment.queryGreenDatabase("SELECT count(*) FROM switchyard_dispatch WHERE state = 'PARKED'").strip(), "no parked group");
        // the approval of the device on GREEN reached BLUE
        JsonNode tokens = new Browser(environment.publicUrl(), blue.baseUrl()).client(DEVICE_CLIENT).pollDevice(device.get("device_code").asText(), clientSecret);
        assertEquals(approving.id(), Browser.claims(tokens.get("access_token").asText()).get("sub").asText());
        HttpResponse<String> retried = controller.requestCutover("GREEN");
        assertFalse(retried.body().contains("BACKLOG_SPILLED"), retried.body());
    }

    // the queue IDs on BLUE's outstanding outbox entries, which only a purge or a restart of the controller changes
    private static String outstandingIncarnations() {
        return environment.queryBlueDatabase("SELECT DISTINCT coalesce(incarnation, '-') FROM switchyard_dispatch WHERE source_cluster = 'BLUE' ORDER BY 1").strip();
    }

    // flips bytes in the middle of GREEN's oldest spill segment, which the controller replaces when it opens the segment to read it back
    private static void corruptOldestGreenSegment(GenericContainer<?> controller) {
        TreeMap<Long, String> segments = new TreeMap<>();
        try (InputStream archive = DockerClientFactory.instance().client().copyArchiveFromContainerCmd(controller.getContainerId(), SPILL_DIRECTORY).exec();
                TarArchiveInputStream tar = new TarArchiveInputStream(archive)) {
            for (TarArchiveEntry entry = tar.getNextEntry(); entry != null; entry = tar.getNextEntry()) {
                Matcher name = GREEN_SEGMENT.matcher(entry.getName().substring(entry.getName().lastIndexOf('/') + 1));
                if (name.matches() && entry.getSize() > 0) {
                    segments.put(Long.parseLong(name.group(1)), name.group());
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        assertFalse(segments.isEmpty(), "a spill segment of GREEN");
        String path = SPILL_DIRECTORY + "/" + segments.firstEntry().getValue();
        byte[] segment = controller.copyFileFromContainer(path, InputStream::readAllBytes);
        for (int i = segment.length / 4; i < segment.length; i += 256) {
            segment[i] ^= (byte) 0xFF;
        }
        controller.copyFileToContainer(Transferable.of(segment, 0644), path);
    }

    private static String sid(JsonNode tokens) {
        return Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
    }

    private static JsonNode green(ControllerNode controller) {
        return controller.status().get("targets").get("GREEN");
    }

    private static JsonNode spill(ControllerNode controller) {
        return green(controller).get("spill");
    }
}
