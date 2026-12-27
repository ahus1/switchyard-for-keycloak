// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.accepted;
import static org.keycloak.switchyard.e2e.SharedEnvironment.apply;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.offlineSession;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.ConsentSnapshot;
import org.keycloak.switchyard.common.IdentityProviderLink;
import org.keycloak.switchyard.common.OrganizationMembership;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.UserUpsert;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * Capture and dispatch of the SPI (T-7, T-25 … T-27), observed through the proxy's status and the state of the other cluster (D-12).
 * Dispatch is synchronous, so the proxy has accepted a batch when the request that produced it returns.
 */
class CaptureIT {

    private static final String IDP = "partner-idp";
    private static final String ORGANIZATION = "acme";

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
        // the code exchange within the same second writes no row, so only the login's session rows may be captured (D-369)
        assertTrue(accepted("GREEN") - before >= 1, "the login's session rows when the login completes");
        String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
        awaitDelivered();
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
        JsonNode refreshed;
        // Keycloak writes a refresh time only once it moves on to a later second
        blueNode.setTimeOffset(60);
        try {
            refreshed = browser.refresh(tokens.get("refresh_token").asText(), clientSecret);
        } finally {
            blueNode.setTimeOffset(0);
            environment.controller().awaitClockAgreement();
        }
        assertEquals(1, accepted("GREEN") - before, "refresh");

        before = accepted("GREEN");
        browser.logout(refreshed.get("refresh_token").asText(), clientSecret);
        assertEquals(1, accepted("GREEN") - before, "logout");
        awaitDelivered();
        assertNull(session(greenNode, user.id(), sid), "the session is gone from GREEN");
    }

    @Test
    void offlineSessionAndItsRefreshAreCaptured() {
        KeycloakNode blueNode = environment.blueNode();
        KeycloakNode greenNode = environment.greenNode();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(blueNode);
        Browser browser = new Browser(environment.publicUrl(), blueNode.baseUrl()).scope("openid offline_access");
        JsonNode tokens = browser.login(user.username(), user.password(), clientSecret);
        JsonNode claims = Browser.claims(tokens.get("refresh_token").asText());
        assertEquals("Offline", claims.get("typ").asText());
        String sid = claims.get("sid").asText();
        awaitDelivered();
        JsonNode source = offlineSession(blueNode, user.id(), sid);
        JsonNode copied = offlineSession(greenNode, user.id(), sid);
        assertNotNull(copied, "the offline session on GREEN");
        assertEquals(source.get("start"), copied.get("start"));
        assertEquals(source.get("clients"), copied.get("clients"));
        assertNull(session(blueNode, user.id(), sid), "Keycloak removes the online session of a login for the first offline access");
        assertNull(session(greenNode, user.id(), sid), "so the online session is gone from GREEN too");

        blueNode.setTimeOffset(60);
        try {
            browser.refresh(tokens.get("refresh_token").asText(), clientSecret);
        } finally {
            blueNode.setTimeOffset(0);
            environment.controller().awaitClockAgreement();
        }
        awaitDelivered();
        JsonNode refreshed = offlineSession(blueNode, user.id(), sid);
        assertTrue(refreshed.get("lastAccess").asLong() > source.get("lastAccess").asLong(), "the refresh on BLUE");
        assertEquals(refreshed.get("lastAccess"), offlineSession(greenNode, user.id(), sid).get("lastAccess"), "the refresh time on GREEN");
    }

    @Test
    void capturedPasswordLogsTheUserInOnTheOtherCluster() {
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(environment.blueNode());
        assertTrue(passwordCredential(user).contains("argon2"), "BLUE's default hash");
        new Browser(environment.publicUrl(), environment.blueNode().baseUrl()).login(user.username(), user.password(), clientSecret);
        awaitDelivered();

        long before = accepted("BLUE");
        new Browser(environment.publicUrl(), environment.greenNode().baseUrl()).login(user.username(), user.password(), clientSecret);

        assertTrue(accepted("BLUE") - before >= 1, "a user that an apply created is captured on GREEN like any other");
        awaitDelivered();
    }

    @Test
    void stalledProxyNeitherDelaysNorFailsTheLogin() {
        Secrets secrets = environment.secrets();
        TestUser user = createUser(environment.blueNode());
        Duration elapsed;
        environment.controller().pause();
        try {
            long started = System.nanoTime();
            new Browser(environment.publicUrl(), environment.blueNode().baseUrl()).login(user.username(), user.password(), secrets.clientSecret());
            elapsed = Duration.ofNanos(System.nanoTime() - started);
        } finally {
            environment.controller().unpause();
            environment.controller().awaitClockAgreement();
        }
        assertTrue(elapsed.compareTo(Duration.ofSeconds(6)) < 0, "two dispatches of at most 2 s each, took " + elapsed);
        awaitDelivered();

        String logs = environment.blueNode().logs();
        assertTrue(logs.lines().anyMatch(line -> line.contains("The dispatch attempt") && line.contains("failed")), "the failed dispatch diagnostic");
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
        // Keycloak writes a refresh time only once it moves on to a later second, and then once per second
        environment.blueNode().setTimeOffset(60);
        try (ExecutorService executor = Executors.newFixedThreadPool(refreshes)) {
            List<Future<JsonNode>> results = new ArrayList<>();
            for (int i = 0; i < refreshes; i++) {
                results.add(executor.submit(() -> new Browser(environment.publicUrl(), environment.blueNode().baseUrl()).refresh(refreshToken, clientSecret)));
            }
            for (Future<JsonNode> result : results) {
                result.get();
            }
        } finally {
            environment.blueNode().setTimeOffset(0);
            environment.controller().awaitClockAgreement();
        }

        assertTrue(accepted("GREEN") - before >= 1, "the refreshes that wrote the session");
        awaitDelivered();
        assertEquals(session(environment.blueNode(), user.id(), sid).get("lastAccess"), session(environment.greenNode(), user.id(), sid).get("lastAccess"));
    }

    @Test
    void adminChangesAndModelEventsAreCaptured() {
        KeycloakNode blueNode = environment.blueNode();
        KeycloakNode greenNode = environment.greenNode();
        TestUser user = createUser(blueNode);
        String path = REALM_PATH + "/users/" + user.id();

        ObjectNode representation = (ObjectNode) blueNode.admin().get(path);
        representation.put("firstName", "Changed");
        blueNode.admin().put(path, representation);
        blueNode.admin().put(path + "/reset-password", Map.of("type", "password", "value", "pw-" + UUID.randomUUID(), "temporary", false));
        blueNode.admin().put(path + "/groups/" + groupId(blueNode, "staff"), Map.of());
        String appId = clientId(blueNode, SwitchyardEnvironment.CLIENT_ID);
        blueNode.admin().post(path + "/role-mappings/clients/" + appId, List.of(blueNode.admin().get(REALM_PATH + "/clients/" + appId + "/roles/viewer")));
        blueNode.admin().post(path + "/federated-identity/" + IDP, Map.of("identityProvider", IDP, "userId", "idp-" + user.id(), "userName", user.username()));
        String organization = organizationId(blueNode);
        blueNode.admin().post(REALM_PATH + "/organizations/" + organization + "/members", user.id());
        awaitDelivered();

        JsonNode copied = greenNode.admin().get(path);
        assertNotNull(copied, "the user on GREEN");
        assertEquals("Changed", copied.get("firstName").asText());
        assertEquals(credentialIds(blueNode, user.id()), credentialIds(greenNode, user.id()), "the reset password");
        assertEquals(List.of("/staff"), texts(greenNode.admin().get(path + "/groups"), "path"));
        assertEquals(List.of("viewer"), texts(greenNode.admin().get(path + "/role-mappings/clients/" + clientId(greenNode, SwitchyardEnvironment.CLIENT_ID)), "name"));
        assertEquals(List.of(IDP), texts(greenNode.admin().get(path + "/federated-identity"), "identityProvider"));
        assertNotNull(greenNode.admin().get(REALM_PATH + "/organizations/" + organizationId(greenNode) + "/members/" + user.id()), "the organization member");

        blueNode.admin().delete(REALM_PATH + "/organizations/" + organization + "/members/" + user.id());
        blueNode.admin().delete(path + "/groups/" + groupId(blueNode, "staff"));
        blueNode.admin().delete(path + "/federated-identity/" + IDP);
        awaitDelivered();
        assertNull(greenNode.admin().get(REALM_PATH + "/organizations/" + organizationId(greenNode) + "/members/" + user.id()), "the member left");
        assertEquals(List.of(), texts(greenNode.admin().get(path + "/groups"), "path"));
        assertEquals(List.of(), texts(greenNode.admin().get(path + "/federated-identity"), "identityProvider"));
    }

    @Test
    void profileUpdateAndAccountDeletionAreCaptured() {
        KeycloakNode blueNode = environment.blueNode();
        KeycloakNode greenNode = environment.greenNode();
        String clientSecret = environment.secrets().clientSecret();
        enableDeleteAccount(blueNode);
        TestUser user = createUser(blueNode);
        String accountId = clientId(blueNode, "account");
        blueNode.admin().post(REALM_PATH + "/users/" + user.id() + "/role-mappings/clients/" + accountId,
                List.of(blueNode.admin().get(REALM_PATH + "/clients/" + accountId + "/roles/delete-account")));
        Browser browser = new Browser(environment.publicUrl(), blueNode.baseUrl());
        JsonNode tokens = browser.login(user.username(), user.password(), clientSecret);
        String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();

        browser.updateFirstName(tokens.get("access_token").asText(), "Renamed");
        awaitDelivered();
        assertEquals("Renamed", greenNode.admin().get(REALM_PATH + "/users/" + user.id()).get("firstName").asText());
        assertTrue(clientSessionIds(greenNode).contains(sid), "the session on GREEN");

        browser.deleteAccount(user.username(), user.password());
        assertNull(blueNode.admin().get(REALM_PATH + "/users/" + user.id()), "the user is gone from BLUE");
        awaitDelivered();
        assertNull(greenNode.admin().get(REALM_PATH + "/users/" + user.id()), "the user is gone from GREEN");
        assertFalse(clientSessionIds(greenNode).contains(sid), "the session is gone from GREEN");
    }

    @Test
    void adminDeletionRemovesTheUserWithItsSessions() {
        KeycloakNode greenNode = environment.greenNode();
        TestUser user = createUser(environment.blueNode());
        String sid = Browser.claims(new Browser(environment.publicUrl(), environment.blueNode().baseUrl())
                .login(user.username(), user.password(), environment.secrets().clientSecret()).get("refresh_token").asText()).get("sid").asText();
        awaitDelivered();
        assertTrue(clientSessionIds(greenNode).contains(sid), "the session on GREEN");

        environment.blueNode().admin().delete(REALM_PATH + "/users/" + user.id());
        awaitDelivered();
        assertNull(greenNode.admin().get(REALM_PATH + "/users/" + user.id()), "the user is gone from GREEN");
        assertFalse(clientSessionIds(greenNode).contains(sid), "the session is gone from GREEN");
    }

    @Test
    void removingAManagedMemberDeletesTheUserOnTheOtherCluster() {
        String userId = UUID.randomUUID().toString();
        String username = "managed-" + userId;
        UserUpsert managed = new UserUpsert(userId, username, username + "@acme.example", true, "Managed", "Member", true, System.currentTimeMillis(),
                null, null, null, null, null, null, List.of(new IdentityProviderLink(IDP, "idp-" + userId, username, null)), null, null,
                List.of(new OrganizationMembership(ORGANIZATION, "MANAGED")), null, null, null, null);
        SwitchyardBatch batch = Sealing.batch(ClusterName.BLUE, "26.6.4", List.of(userId), List.of(), null, List.of(managed), null);
        for (KeycloakNode node : List.of(environment.blueNode(), environment.greenNode())) {
            assertEquals(200, apply(node, environment.secrets().switchyardSecret(), batch).statusCode(), node.name());
            assertEquals("MANAGED", node.admin().get(REALM_PATH + "/organizations/" + organizationId(node) + "/members/" + userId)
                    .get("membershipType").asText(), node.name());
        }

        environment.blueNode().admin().delete(REALM_PATH + "/organizations/" + organizationId(environment.blueNode()) + "/members/" + userId);
        assertNull(environment.blueNode().admin().get(REALM_PATH + "/users/" + userId), "Keycloak deletes a managed member it removes");
        awaitDelivered();
        assertNull(environment.greenNode().admin().get(REALM_PATH + "/users/" + userId), "the user is gone from GREEN");
    }

    @ParameterizedTest
    @EnumSource(ClusterName.class)
    void adminSessionRemovalsAreCaptured(ClusterName source) {
        KeycloakNode sourceNode = node(source);
        KeycloakNode targetNode = node(source == ClusterName.BLUE ? ClusterName.GREEN : ClusterName.BLUE);
        TestUser user = createUser(sourceNode);
        String sid = Browser.claims(offlineLogin(new Browser(environment.publicUrl(), sourceNode.baseUrl()), user).get("refresh_token").asText())
                .get("sid").asText();
        awaitDelivered();
        assertNotNull(session(targetNode, user.id(), sid), "the online session on " + targetNode.name());
        assertNotNull(offlineSession(targetNode, user.id(), sid), "the offline session on " + targetNode.name());

        sourceNode.admin().delete(REALM_PATH + "/sessions/" + sid);
        awaitDelivered();
        assertNull(session(targetNode, user.id(), sid), "the online session is gone");
        assertNotNull(offlineSession(targetNode, user.id(), sid), "the offline session stays");

        sourceNode.admin().delete(REALM_PATH + "/sessions/" + sid + "?isOffline=true");
        awaitDelivered();
        assertNull(offlineSession(targetNode, user.id(), sid), "the offline session is gone");
        String logs = sourceNode.logs();
        assertTrue(logs.contains("SESSION_LOGOUT " + sid + " of " + user.id()), "the user of the online session in the batch");
        assertTrue(logs.contains("SESSION_LOGOUT " + sid + " offline of " + user.id()), "the user of the offline session in the batch");
    }

    @Test
    void adminSignOutIsCaptured() {
        KeycloakNode blueNode = environment.blueNode();
        KeycloakNode greenNode = environment.greenNode();
        TestUser user = createUser(blueNode);
        String path = REALM_PATH + "/users/" + user.id();
        String sid = Browser.claims(new Browser(environment.publicUrl(), blueNode.baseUrl())
                .login(user.username(), user.password(), environment.secrets().clientSecret()).get("refresh_token").asText()).get("sid").asText();
        awaitDelivered();
        assertNotNull(session(greenNode, user.id(), sid), "the session on GREEN");

        blueNode.admin().post(path + "/logout", Map.of());
        awaitDelivered();
        assertNull(session(greenNode, user.id(), sid), "the session is gone from GREEN");
        JsonNode notBefore = blueNode.admin().get(path).get("notBefore");
        assertTrue(notBefore.asInt() > 0, "the sign-out sets not-before on BLUE");
        assertEquals(notBefore, greenNode.admin().get(path).get("notBefore"), "not-before on GREEN");
    }

    @Test
    void revokingTheOfflineTokenRemovesBothSessionFormsOnTheOtherCluster() {
        KeycloakNode blueNode = environment.blueNode();
        KeycloakNode greenNode = environment.greenNode();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(blueNode);
        Browser browser = new Browser(environment.publicUrl(), blueNode.baseUrl());
        String refreshToken = offlineLogin(browser, user).get("refresh_token").asText();
        String sid = Browser.claims(refreshToken).get("sid").asText();
        awaitDelivered();
        assertNotNull(offlineSession(greenNode, user.id(), sid), "the offline session on GREEN");

        browser.revoke(refreshToken, clientSecret);
        assertNull(offlineSession(blueNode, user.id(), sid), "the revocation removes the offline session on BLUE");
        assertNull(session(blueNode, user.id(), sid), "and the online session it no longer needs");
        awaitDelivered();
        assertNull(offlineSession(greenNode, user.id(), sid), "the offline session is gone from GREEN");
        assertNull(session(greenNode, user.id(), sid), "the online session is gone from GREEN");
    }

    @Test
    void revokingTheGrantInTheAccountConsoleRemovesTheOfflineSessionOnTheOtherCluster() {
        KeycloakNode blueNode = environment.blueNode();
        KeycloakNode greenNode = environment.greenNode();
        TestUser user = createUser(blueNode);
        Browser browser = new Browser(environment.publicUrl(), blueNode.baseUrl());
        JsonNode tokens = offlineLogin(browser, user);
        String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
        awaitDelivered();
        assertNotNull(offlineSession(greenNode, user.id(), sid), "the offline session on GREEN");

        browser.revokeConsent(tokens.get("access_token").asText(), SwitchyardEnvironment.CLIENT_ID);
        assertNull(offlineSession(blueNode, user.id(), sid), "the revocation removes the offline session on BLUE");
        awaitDelivered();
        assertNull(offlineSession(greenNode, user.id(), sid), "the offline session is gone from GREEN");
        assertNotNull(session(greenNode, user.id(), sid), "without a consent, the online session stays");
        assertEquals(clients(blueNode, user.id(), sid), clients(greenNode, user.id(), sid), "the online client sessions");
    }

    @Test
    void adminConsentRevocationDetachesTheClientOnTheOtherCluster() {
        KeycloakNode blueNode = environment.blueNode();
        KeycloakNode greenNode = environment.greenNode();
        TestUser user = createUser(blueNode);
        String path = REALM_PATH + "/users/" + user.id();
        String sid = Browser.claims(offlineLogin(new Browser(environment.publicUrl(), blueNode.baseUrl()), user).get("refresh_token").asText())
                .get("sid").asText();
        awaitDelivered();
        UserUpsert consent = new UserUpsert(user.id(), null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, List.of(new ConsentSnapshot(SwitchyardEnvironment.CLIENT_ID, List.of("profile"))), null, null);
        SwitchyardBatch batch = Sealing.batch(ClusterName.BLUE, "26.6.4", List.of(user.id()), List.of(), null, List.of(consent), null);
        for (KeycloakNode node : List.of(blueNode, greenNode)) {
            assertEquals(200, apply(node, environment.secrets().switchyardSecret(), batch).statusCode(), node.name());
        }

        blueNode.admin().delete(path + "/consents/" + SwitchyardEnvironment.CLIENT_ID);
        assertFalse(clients(blueNode, user.id(), sid).contains(SwitchyardEnvironment.CLIENT_ID), "the revoked consent detaches the client on BLUE");
        awaitDelivered();
        assertEquals(List.of(), texts(greenNode.admin().get(path + "/consents"), "clientId"), "no consent and no offline token on GREEN");
        assertNull(offlineSession(greenNode, user.id(), sid), "the offline session is gone from GREEN");
        assertEquals(clients(blueNode, user.id(), sid), clients(greenNode, user.id(), sid), "the online client sessions");
    }

    // R-SPI-27, L-10: the endpoint is new in 26.8.0
    @Test
    void endingAnApplicationsSessionsRemovesBothSessionFormsOnTheOtherCluster() {
        String green = E2eSettings.load().greenVersion();
        assumeTrue(E2eSettings.atLeast(green, "26.8.0"), "ending an application's sessions needs Keycloak 26.8.0 on GREEN, which runs " + green);
        KeycloakNode greenNode = environment.greenNode();
        KeycloakNode blueNode = environment.blueNode();
        TestUser user = createUser(greenNode);
        JsonNode tokens = offlineLogin(new Browser(environment.publicUrl(), greenNode.baseUrl()), user);
        String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
        awaitDelivered();
        assertNotNull(session(blueNode, user.id(), sid), "the online session on BLUE");
        assertNotNull(offlineSession(blueNode, user.id(), sid), "the offline session on BLUE");

        new Browser(environment.publicUrl(), greenNode.baseUrl()).endApplicationSessions(tokens.get("access_token").asText(), SwitchyardEnvironment.CLIENT_ID);
        assertNull(session(greenNode, user.id(), sid), "the online session is gone from GREEN");
        assertNull(offlineSession(greenNode, user.id(), sid), "the offline session is gone from GREEN");
        awaitDelivered();
        assertNull(session(blueNode, user.id(), sid), "the online session is gone from BLUE");
        assertNull(offlineSession(blueNode, user.id(), sid), "the offline session is gone from BLUE");
    }

    /**
     * Logs in online and then requests an offline token with the SSO session, so that both session forms exist on the source.
     * A login that requests the offline token right away makes Keycloak remove the online session in the code exchange.
     */
    /** R-SML-3, D-184: a SAML single logout starts without an event, yet the user session's new state is sent. */
    @Test
    void aSessionStateChangeWithoutAnEventIsCaptured() {
        KeycloakNode blueNode = environment.blueNode();
        TestUser user = createUser(blueNode);
        Browser browser = new Browser(environment.publicUrl(), blueNode.baseUrl());
        browser.login(user.username(), user.password(), environment.secrets().clientSecret());
        browser.samlIdpInitiated("saml-a");
        browser.samlIdpInitiated("saml-b");
        awaitDelivered();

        long before = accepted("GREEN");
        var toB = browser.samlRedirect("SAMLRequest", SamlIT.logoutRequest(SamlIT.CLIENT_A, user.username()));
        assertEquals(302, toB.statusCode(), toB.body());
        assertTrue(toB.headers().firstValue("Location").orElse("").startsWith("https://saml-b.example/logout?"), "the logout is open");
        assertTrue(accepted("GREEN") > before, "the state LOGGING_OUT, which raises no event, is sent");
    }

    private static JsonNode offlineLogin(Browser browser, TestUser user) {
        String clientSecret = environment.secrets().clientSecret();
        browser.login(user.username(), user.password(), clientSecret);
        JsonNode tokens = browser.scope("openid offline_access").redeem(Browser.codeOf(browser.authorizeWithSso()), clientSecret);
        assertEquals("Offline", Browser.claims(tokens.get("refresh_token").asText()).get("typ").asText());
        return tokens;
    }

    private static KeycloakNode node(ClusterName name) {
        return name == ClusterName.BLUE ? environment.blueNode() : environment.greenNode();
    }

    // The client IDs of an online session on a node; none if the session is gone.
    private static List<String> clients(KeycloakNode node, String userId, String sid) {
        JsonNode session = session(node, userId, sid);
        List<String> clients = new ArrayList<>();
        if (session != null) {
            session.get("clients").forEach(client -> clients.add(client.asText()));
        }
        return clients.stream().sorted().toList();
    }

    private static void enableDeleteAccount(KeycloakNode node) {
        ObjectNode action = (ObjectNode) node.admin().get(REALM_PATH + "/authentication/required-actions/delete_account");
        action.put("enabled", true);
        node.admin().put(REALM_PATH + "/authentication/required-actions/delete_account", action);
    }

    private static String clientId(KeycloakNode node, String clientId) {
        return node.admin().get(REALM_PATH + "/clients?clientId=" + clientId).get(0).get("id").asText();
    }

    private static String groupId(KeycloakNode node, String name) {
        for (JsonNode group : node.admin().get(REALM_PATH + "/groups")) {
            if (group.get("name").asText().equals(name)) {
                return group.get("id").asText();
            }
        }
        throw new IllegalStateException("No group " + name);
    }

    private static String organizationId(KeycloakNode node) {
        for (JsonNode organization : node.admin().get(REALM_PATH + "/organizations")) {
            if (organization.get("alias").asText().equals(ORGANIZATION)) {
                return organization.get("id").asText();
            }
        }
        throw new IllegalStateException("No organization " + ORGANIZATION);
    }

    private static List<String> credentialIds(KeycloakNode node, String userId) {
        return texts(node.admin().get(REALM_PATH + "/users/" + userId + "/credentials"), "id");
    }

    // The IDs of the user sessions of the test client on a node.
    private static List<String> clientSessionIds(KeycloakNode node) {
        return texts(node.admin().get(REALM_PATH + "/clients/" + clientId(node, SwitchyardEnvironment.CLIENT_ID) + "/user-sessions?max=1000"), "id");
    }

    private static List<String> texts(JsonNode array, String field) {
        List<String> values = new ArrayList<>();
        array.forEach(item -> values.add(item.get(field).asText()));
        return values;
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
