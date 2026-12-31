// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.TIMEOUT;
import static org.keycloak.switchyard.e2e.SharedEnvironment.apply;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * Final endings end to end (040): a sign-out, a deleted user and a used single-use record stay final on both clusters when a change of the other
 * cluster crosses them, and a change of the serving cluster wins over a crossing change of the other (R-TST-50 to R-TST-52).
 * <p>
 * Every link from a cluster to the other cluster and to the controller runs through a relay, so a test makes two changes cross by cutting both
 * clusters' links, writing on each cluster and restoring the links. Only the Maven profile {@code extended} runs it (D-50).
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class FinalEndingsIT {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final String OUTBOX = REALM_PATH + "/switchyard/outbox";
    private static final String SENDS = "switchyard_capture_send_seconds_count";
    /** Long enough for several capture refreshes and sends, so a change that is held would have arrived otherwise. */
    private static final Duration HELD = Duration.ofSeconds(5);

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(() -> environment == null ? "no environment" : environment.diagnostics());

    @BeforeAll
    static void start() {
        environment = SwitchyardEnvironment.startWithClusterLinks();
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

    @AfterEach
    void restore() {
        restoreLinks();
        // a failed case must not leave dead letters that hold the next one
        blue().admin().send("DELETE", OUTBOX + "?all=true", "");
        green().admin().send("DELETE", OUTBOX + "?all=true", "");
        ControllerNode controller = environment.controller();
        if (!"BLUE".equals(controller.status().path("mode").asText())) {
            controller.cutover("BLUE");
        }
        awaitDelivered(environment);
        if (!"proxy".equals(controller.status().path("route").asText())) {
            controller.route("proxy");
            awaitNodeRoute("proxy");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"proxy", "direct"})
    @Order(1)
    void aSignOutCrossingARefreshStaysFinalAlsoWhenTheControllerRestartsBetweenThem(String route) {
        useRoute(route);
        TestUser user = createUser(blue());
        JsonNode tokens = new Browser(environment.publicUrl(), blue().baseUrl()).login(user.username(), user.password(), clientSecret());
        String sid = sid(tokens);
        awaitDelivered(environment);
        assertNotNull(session(green(), user.id(), sid), "the session on GREEN");

        cutLinks();
        blue().admin().delete(REALM_PATH + "/sessions/" + sid);
        environment.restartController();
        refreshLater(green(), tokens);
        restoreLinks();
        environment.controller().awaitClockAgreement();

        awaitDelivered(environment);
        assertNull(session(blue(), user.id(), sid), "the sign-out stays final on BLUE");
        assertNull(session(green(), user.id(), sid), "the sign-out reaches GREEN");
        assertNoDeadLetters();
    }

    @ParameterizedTest
    @ValueSource(strings = {"proxy", "direct"})
    @Order(2)
    void aDeletedUserCrossingAnUpdateStaysDeleted(String route) {
        useRoute(route);
        TestUser user = createUser(blue());
        awaitDelivered(environment);

        cutLinks();
        blue().admin().delete(userPath(user.id()));
        green().admin().put(userPath(user.id()), Map.of("firstName", "Crossing"));
        restoreLinks();

        awaitDelivered(environment);
        assertNull(blue().admin().get(userPath(user.id())), "the delete stays final on BLUE");
        assertNull(green().admin().get(userPath(user.id())), "the delete reaches GREEN");
        assertNoDeadLetters();
    }

    @ParameterizedTest
    @ValueSource(strings = {"proxy", "direct"})
    @Order(3)
    void aUserDeletedAndCreatedAgainUnderTheSameIdReplicates(String route) {
        useRoute(route);
        TestUser user = createUser(blue());
        awaitDelivered(environment);

        // on either cluster
        recreate(blue(), user, "Again");
        awaitDelivered(environment);
        assertEquals("Again", firstName(green(), user.id()));
        recreate(green(), user, "Twice");
        awaitDelivered(environment);
        assertEquals("Twice", firstName(blue(), user.id()));

        // a federated user without import: the federation keeps it, and a write creates its local data again
        String federated = "f:" + SwitchyardEnvironment.TEST_FEDERATION_ID + ":" + SwitchyardEnvironment.TEST_FEDERATION_USERS.get("proxy".equals(route) ? 0 : 1);
        setFederatedFirstName(blue(), federated, "Before");
        awaitDelivered(environment);
        assertEquals("Before", firstName(green(), federated));
        green().admin().delete(userPath(federated));
        setFederatedFirstName(green(), federated, "After");
        awaitDelivered(environment);
        assertEquals("After", firstName(blue(), federated));
        assertNoDeadLetters();
    }

    @ParameterizedTest
    @ValueSource(strings = {"proxy", "direct"})
    @Order(4)
    void aRecreatedUserWaitsForItsDeleteThatAnAdministratorSendsAgainAfterItBecameADeadLetter(String route) {
        useRoute(route);
        TestUser user = createUser(blue());
        awaitDelivered(environment);

        environment.clusterLinks("BLUE", false, false);
        blue().admin().delete(userPath(user.id()));
        // a delete the relay cannot read, as a damaged row would be
        environment.queryBlueDatabase("UPDATE switchyard_outbox SET sealed_item = 'x' || sealed_item WHERE source_cluster = 'BLUE' AND owner_key = 'user:"
                + user.id() + "'");
        create(blue(), user, "Revived");
        environment.clusterLinks("BLUE", true, true);

        Await.until(TIMEOUT, "BLUE's delete a dead letter", () -> !deadLetterIds(blue(), "user:" + user.id()).isEmpty());
        sleep(HELD);
        assertEquals(user.username(), green().admin().get(userPath(user.id())).path("username").asText(), "GREEN keeps the user");
        assertFalse("Revived".equals(firstName(green(), user.id())), "the recreation waits for the delete");

        List<String> ids = deadLetterIds(blue(), "user:" + user.id());
        for (String id : ids) {
            environment.queryBlueDatabase("UPDATE switchyard_outbox SET sealed_item = substr(sealed_item, 2) WHERE obligation_id = '" + id
                    + "' AND sealed_item LIKE 'x%'");
        }
        HttpResponse<String> requeued = blue().admin().send("POST", OUTBOX + "/requeue?" + query(ids), "");
        assertEquals(200, requeued.statusCode(), requeued.body());

        awaitDelivered(environment);
        assertEquals("Revived", firstName(green(), user.id()), "the recreation follows its delete");
        assertNoDeadLetters();
    }

    @ParameterizedTest
    @ValueSource(strings = {"proxy", "direct"})
    @Order(5)
    void bothClustersDeletingTheSameUserAfterAnUnconfirmedUpdateFinish(String route) {
        useRoute(route);
        TestUser user = createUser(blue());
        awaitDelivered(environment);

        cutLinks();
        blue().admin().put(userPath(user.id()), Map.of("firstName", "Blue"));
        blue().admin().delete(userPath(user.id()));
        green().admin().put(userPath(user.id()), Map.of("firstName", "Green"));
        green().admin().delete(userPath(user.id()));
        restoreLinks();

        awaitDelivered(environment);
        assertNull(blue().admin().get(userPath(user.id())));
        assertNull(green().admin().get(userPath(user.id())));
        assertNoDeadLetters();
        assertNoParkedGroups();
    }

    @Test
    @Order(6)
    void aSingleUseRecordRemovedWhileTheOtherClusterPutsItStaysRemoved() {
        TestUser user = createUser(blue());
        String key = pushAuthorizationRequest(blue());
        awaitDelivered(environment);

        cutLinks();
        // Keycloak removes the record only once the authorization completes, not when it shows the login form
        new Browser(environment.publicUrl(), green().baseUrl()).requestUri("urn:ietf:params:oauth:request_uri:" + key)
                .login(user.username(), user.password(), clientSecret());
        String secret = environment.secrets().switchyardSecret();
        SingleUsePut put = new SingleUsePut("par:" + key, System.currentTimeMillis() + 60_000,
                Map.of("client_id", SwitchyardEnvironment.CLIENT_ID, "response_type", "code", "scope", "openid", "redirect_uri",
                        SwitchyardEnvironment.REDIRECT_URI, "state", "s", "par.created.time", Long.toString(System.currentTimeMillis())));
        HttpResponse<String> crossing = apply(green(), secret, Sealing.batch(environment.secrets().encryptionKey(), SharedEnvironment.epoch(blue(), secret),
                ClusterName.BLUE, "26.6.4", List.of(), List.of(), null, List.of(put), null));
        assertEquals(409, crossing.statusCode(), crossing.body());
        assertTrue(crossing.body().contains("CROSSING_CHANGE"), crossing.body());
        restoreLinks();

        awaitDelivered(environment);
        assertNotEquals(200, ApplyIT.authorize(blue(), key), "the use reaches BLUE");
        assertNotEquals(200, ApplyIT.authorize(green(), key), "the record stays used on GREEN");
    }

    @Test
    @Order(7)
    void aSignOutOfAllSessionsCrossingANewLoginLeavesBothClustersWithTheSameSessions() {
        TestUser user = createUser(blue());
        String first = sid(new Browser(environment.publicUrl(), blue().baseUrl()).login(user.username(), user.password(), clientSecret()));
        String second = sid(new Browser(environment.publicUrl(), blue().baseUrl()).login(user.username(), user.password(), clientSecret()));
        awaitDelivered(environment);

        cutLinks();
        blue().admin().post(userPath(user.id()) + "/logout", Map.of());
        new Browser(environment.publicUrl(), green().baseUrl()).login(user.username(), user.password(), clientSecret());
        restoreLinks();

        awaitDelivered(environment);
        List<String> onBlue = sessionIds(blue(), user.id());
        assertEquals(onBlue, sessionIds(green(), user.id()), "the same sessions on both clusters");
        assertFalse(onBlue.contains(first) || onBlue.contains(second), "the signed-out sessions stay gone: " + onBlue);
    }

    @Test
    @Order(8)
    void aChangeOfTheServingClusterWinsAndTheReceiptsGoOnceReleased() {
        TestUser user = createUser(blue());
        awaitDelivered(environment);

        // receipts of earlier cases may stay, such as one of an obligation that became a dead letter (R-SPI-125)
        Set<String> earlier = receipts();
        cutLinks();
        blue().admin().put(userPath(user.id()), Map.of("firstName", "Serving"));
        green().admin().put(userPath(user.id()), Map.of("firstName", "Standby"));
        restoreLinks();

        awaitDelivered(environment);
        assertEquals("Serving", firstName(blue(), user.id()));
        assertEquals("Serving", firstName(green(), user.id()));
        assertNoParkedGroups();

        // R-TST-52: a target deletes the receipts once their source released them
        Await.until(TIMEOUT, "no receipts of the crossing on either cluster", () -> earlier.containsAll(receipts()));
    }

    @Test
    @Order(9)
    void aChangeOfTheDrainedClusterCrossingAChangeOnTheDrainTargetEndsWithTheTargetsState() {
        TestUser user = createUser(blue());
        awaitDelivered(environment);
        ControllerNode controller = environment.controller();

        controller.cutover("GREEN", Duration.ofMinutes(10));
        controller.awaitMode("DRAINING_TO_GREEN");
        cutLinks();
        blue().admin().put(userPath(user.id()), Map.of("firstName", "Drained"));
        green().admin().put(userPath(user.id()), Map.of("firstName", "Target"));
        restoreLinks();

        controller.cutover("GREEN");
        awaitDelivered(environment);
        assertEquals("Target", firstName(blue(), user.id()));
        assertEquals("Target", firstName(green(), user.id()));
    }

    @Test
    @Order(10)
    void aSignOutThatBecameADeadLetterHoldsTheSessionUntilAnAdministratorActs() {
        TestUser user = createUser(blue());
        JsonNode requeuedTokens = new Browser(environment.publicUrl(), blue().baseUrl()).login(user.username(), user.password(), clientSecret());
        JsonNode removedTokens = new Browser(environment.publicUrl(), blue().baseUrl()).login(user.username(), user.password(), clientSecret());
        String requeued = sid(requeuedTokens);
        String removed = sid(removedTokens);
        awaitDelivered(environment);

        cutLinks();
        for (String sid : List.of(requeued, removed)) {
            blue().admin().delete(REALM_PATH + "/sessions/" + sid);
            environment.queryBlueDatabase("UPDATE switchyard_outbox SET sealed_item = 'x' || sealed_item WHERE source_cluster = 'BLUE' AND owner_key = 'session:"
                    + sid + "'");
        }
        for (JsonNode tokens : List.of(requeuedTokens, removedTokens)) {
            refreshLater(green(), tokens);
        }
        restoreLinks();
        environment.controller().awaitClockAgreement();

        Await.until(TIMEOUT, "both sign-outs dead letters on BLUE",
                () -> !deadLetterIds(blue(), "session:" + requeued).isEmpty() && !deadLetterIds(blue(), "session:" + removed).isEmpty());
        Await.until(TIMEOUT, "GREEN's refreshes parked", () -> parkedGroups("GREEN") >= 2);
        sleep(HELD);
        assertNull(session(blue(), user.id(), requeued), "BLUE refuses the refresh while its sign-out is a dead letter");
        assertNotNull(session(green(), user.id(), requeued), "GREEN keeps the session while the sign-out is a dead letter");

        List<String> repaired = deadLetterIds(blue(), "session:" + requeued);
        for (String id : repaired) {
            environment.queryBlueDatabase("UPDATE switchyard_outbox SET sealed_item = substr(sealed_item, 2) WHERE obligation_id = '" + id
                    + "' AND sealed_item LIKE 'x%'");
        }
        assertEquals(200, blue().admin().send("POST", OUTBOX + "/requeue?" + query(repaired), "").statusCode());
        assertEquals(200, blue().admin().send("DELETE", OUTBOX + "?" + query(deadLetterIds(blue(), "session:" + removed)), "").statusCode());

        awaitDelivered(environment);
        assertNull(session(blue(), user.id(), requeued), "the sign-out sent again stays final on BLUE");
        assertNull(session(green(), user.id(), requeued), "the sign-out sent again reaches GREEN");
        assertNotNull(session(blue(), user.id(), removed), "without the removed sign-out, GREEN's refresh applies on BLUE");
        assertNotNull(session(green(), user.id(), removed), "GREEN keeps the session whose sign-out was removed");
        assertNoParkedGroups();
    }

    @Test
    @Order(11)
    void onTheDirectRouteANodeSendsNothingWhileItsCheckOfTheOtherClusterFails() {
        useRoute("direct");
        TestUser first = createUser(blue());
        awaitDelivered(environment);

        environment.clusterLinks("BLUE", false, true);
        blue().admin().put(userPath(first.id()), Map.of("firstName", "Unanswered"));
        Await.until(TIMEOUT, "BLUE's nodes find GREEN unreachable", () -> nodes("BLUE").allMatch(node -> !node.path("peerReachable").asBoolean(true)));
        double sends = SharedEnvironment.scrape(blue(), SENDS);
        TestUser second = createUser(blue());
        sleep(HELD);
        assertNull(green().admin().get(userPath(second.id())), "GREEN does not have the user yet");
        // a claim may start an attempt, which ends before its send while the check fails
        assertEquals(sends, SharedEnvironment.scrape(blue(), SENDS), "BLUE sends nothing while its check of GREEN fails");

        environment.clusterLinks("BLUE", true, true);
        awaitDelivered(environment);
        assertEquals("Unanswered", firstName(green(), first.id()));
        assertNotNull(green().admin().get(userPath(second.id())), "BLUE sends again once a check succeeds");
    }

    // R-SPI-127, R-APL-7: a change naming a role that only BLUE has waits at BLUE and applies once GREEN has the role too
    @Test
    @Order(12)
    void aUserChangeNamingARoleOnlyTheSourceHasAppliesOnceTheOtherClusterHasIt() {
        useRoute("proxy");
        TestUser user = createUser(blue());
        awaitDelivered(environment);
        String role = "only-blue-" + UUID.randomUUID();
        blue().admin().post(REALM_PATH + "/roles", Map.of("name", role));
        try {
            blue().admin().post(userPath(user.id()) + "/role-mappings/realm", List.of(blue().admin().get(REALM_PATH + "/roles/" + role)));
            sleep(HELD);
            assertFalse(realmRoles(green(), user.id()).contains(role), "GREEN cannot apply the change yet");
            assertNoDeadLetters();

            green().admin().post(REALM_PATH + "/roles", Map.of("name", role));
            awaitDelivered(environment);
            assertTrue(realmRoles(green(), user.id()).contains(role), "the change applies once GREEN has the role");
            assertNoDeadLetters();
        } finally {
            blue().admin().delete(REALM_PATH + "/roles/" + role);
            if (green().admin().get(REALM_PATH + "/roles/" + role) != null) {
                green().admin().delete(REALM_PATH + "/roles/" + role);
            }
        }
    }

    private static List<String> realmRoles(KeycloakNode node, String userId) {
        return node.admin().get(userPath(userId) + "/role-mappings/realm").valueStream().map(role -> role.get("name").asText()).toList();
    }

    /**
     * Refreshes a session on a node a little later, as Keycloak writes a refresh time only once it moves on to a later second; the offset stays
     * short, as the node's delivery takes its due times from the shifted clock and would hold a failed send for as long.
     */
    private static void refreshLater(KeycloakNode node, JsonNode tokens) {
        node.setTimeOffset(2);
        try {
            new Browser(environment.publicUrl(), node.baseUrl()).refresh(tokens.get("refresh_token").asText(), clientSecret());
        } finally {
            node.setTimeOffset(0);
        }
    }

    /** The obligation IDs of the receipts on both clusters, each with its cluster. */
    private static Set<String> receipts() {
        Set<String> receipts = new TreeSet<>();
        environment.queryBlueDatabase("SELECT obligation_id FROM switchyard_receipt").lines().filter(line -> !line.isBlank())
                .forEach(id -> receipts.add("BLUE:" + id.strip()));
        environment.queryGreenDatabase("SELECT obligation_id FROM switchyard_receipt").lines().filter(line -> !line.isBlank())
                .forEach(id -> receipts.add("GREEN:" + id.strip()));
        return receipts;
    }

    private static void cutLinks() {
        environment.clusterLinks("BLUE", false, false);
        environment.clusterLinks("GREEN", false, false);
    }

    private static void restoreLinks() {
        environment.clusterLinks("BLUE", true, true);
        environment.clusterLinks("GREEN", true, true);
    }

    private static void useRoute(String route) {
        environment.controller().route(route);
        awaitNodeRoute(route);
    }

    private static void awaitNodeRoute(String route) {
        Await.until(TIMEOUT, "every node on the route " + route,
                () -> nodes("BLUE").allMatch(node -> route.equals(node.path("route").asText()))
                        && nodes("GREEN").allMatch(node -> route.equals(node.path("route").asText())));
    }

    private static java.util.stream.Stream<JsonNode> nodes(String cluster) {
        return environment.controller().status().path("targets").path(cluster).path("nodes").valueStream();
    }

    private static long parkedGroups(String cluster) {
        return environment.controller().status().path("targets").path(cluster).path("capture").path("outbox").path("parkedGroups").asLong();
    }

    private static void assertNoParkedGroups() {
        Await.until(TIMEOUT, "no parked groups", () -> parkedGroups("BLUE") == 0 && parkedGroups("GREEN") == 0);
    }

    private static void assertNoDeadLetters() {
        assertTrue(blue().admin().get(OUTBOX).get("deadLetters").isEmpty(), "no dead letters on BLUE");
        assertTrue(green().admin().get(OUTBOX).get("deadLetters").isEmpty(), "no dead letters on GREEN");
    }

    private static List<String> deadLetterIds(KeycloakNode node, String entity) {
        return node.admin().get(OUTBOX).get("deadLetters").valueStream().filter(entry -> entity.equals(entry.path("entity").asText()))
                .map(entry -> entry.get("id").asText()).toList();
    }

    private static String query(List<String> ids) {
        return ids.stream().map(id -> "id=" + URLEncoder.encode(id, StandardCharsets.UTF_8)).collect(Collectors.joining("&"));
    }

    /** Deletes a local user and creates it again under the same ID with a new first name. */
    private static void recreate(KeycloakNode node, TestUser user, String firstName) {
        node.admin().delete(userPath(user.id()));
        create(node, user, firstName);
    }

    /** Creates a local user under the ID of a deleted one. */
    private static void create(KeycloakNode node, TestUser user, String firstName) {
        node.admin().post(REALM_PATH + "/partialImport", Map.of("ifResourceExists", "FAIL", "users", List.of(Map.of("id", user.id(), "username",
                user.username(), "enabled", true, "firstName", firstName, "lastName", "User", "email", user.username() + "@example.org"))));
    }

    private static void setFederatedFirstName(KeycloakNode node, String userId, String value) {
        int status = node.admin().send("PUT", REALM_PATH + "/switchyard-test/users/" + userId + "/attributes/firstName", value).statusCode();
        assertEquals(204, status, "the test extension's write");
    }

    private static String firstName(KeycloakNode node, String userId) {
        JsonNode user = node.admin().get(userPath(userId));
        return user == null ? null : user.path("firstName").asText(null);
    }

    private static List<String> sessionIds(KeycloakNode node, String userId) {
        return node.admin().get(userPath(userId) + "/sessions").valueStream().map(session -> session.get("id").asText()).sorted().toList();
    }

    /** Pushes an authorization request to a node and returns the key of its single-use record. */
    private static String pushAuthorizationRequest(KeycloakNode node) {
        String form = Map.of("client_id", SwitchyardEnvironment.CLIENT_ID, "client_secret", clientSecret(), "response_type", "code", "scope", "openid",
                "redirect_uri", SwitchyardEnvironment.REDIRECT_URI, "state", "s").entrySet().stream()
                .map(entry -> entry.getKey() + "=" + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8)).collect(Collectors.joining("&"));
        HttpRequest request = HttpRequest.newBuilder(URI.create(node.baseUrl() + "/realms/" + SwitchyardEnvironment.REALM
                + "/protocol/openid-connect/ext/par/request")).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build();
        try {
            HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(201, response.statusCode(), response.body());
            String requestUri = JSON.readTree(response.body()).get("request_uri").asText();
            return requestUri.substring(requestUri.lastIndexOf(':') + 1);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static String userPath(String userId) {
        return REALM_PATH + "/users/" + userId;
    }

    private static String sid(JsonNode tokens) {
        return Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
    }

    private static String clientSecret() {
        return environment.secrets().clientSecret();
    }

    private static KeycloakNode blue() {
        return environment.blueNode();
    }

    private static KeycloakNode green() {
        return environment.greenNode();
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
