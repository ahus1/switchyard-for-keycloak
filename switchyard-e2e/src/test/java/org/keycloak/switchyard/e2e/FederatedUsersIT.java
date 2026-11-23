// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.apply;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.credential;
import static org.keycloak.switchyard.e2e.SharedEnvironment.remainingRecoveryCodes;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.common.ClearFields;
import org.keycloak.switchyard.common.ClientSessionSnapshot;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.FederatedUserUpsert;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.UserLogout;
import org.keycloak.switchyard.common.UserUpsert;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * The scenario of Milestone 2e (D-119): users without import and writes without events reach the other cluster.
 * <p>
 * It runs in the shared environment with its own users and the users of the test federation (D-118), and leaves the
 * proxy in mode {@code BLUE}.
 */
class FederatedUsersIT {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    /** The test federation's users have no import: their ID names the component and the external username (A-48). */
    @Test
    void userOfTheTestFederationLogsInOnBlue() {
        KeycloakNode blue = environment.blueNode();
        String username = SwitchyardEnvironment.TEST_FEDERATION_USERS.getFirst();
        JsonNode tokens = new Browser(environment.publicUrl(), blue.baseUrl())
                .login(username, environment.secrets().userPassword(), environment.secrets().clientSecret());
        assertEquals("f:" + SwitchyardEnvironment.TEST_FEDERATION_ID + ":" + username,
                Browser.claims(tokens.get("access_token").asText()).get("sub").asText());
    }

    /**
     * R-SPI-24, D-112, R-APL-24: a write to federated storage of a user without import sends a {@code FEDERATED_USER_UPSERT}, which GREEN applies.
     * That a login alone sends no user item is covered by {@code CaptureContextTest} and step 6.
     */
    @Test
    void writeToFederatedStorageReachesGreen() {
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        String userId = federatedUser(1);
        String sid = Browser.claims(login(blue, 1).get("refresh_token").asText()).get("sid").asText();
        Await.until(SharedEnvironment.TIMEOUT, "the session on GREEN", () -> session(green, userId, sid) != null);
        assertEquals("Federated", green.admin().get(REALM_PATH + "/users/" + userId).path("firstName").asText(), "the federation's default");

        String value = "Set-" + UUID.randomUUID();
        setFirstName(blue, userId, value);
        Await.until(SharedEnvironment.TIMEOUT, "the attribute on GREEN",
                () -> value.equals(green.admin().get(REALM_PATH + "/users/" + userId).path("firstName").asText()));
    }

    /** Step 1: a user without import sets up OTP on BLUE, then logs in with an OTP code on GREEN, and on BLUE again after the rollback. */
    @Test
    void otpSetUpOnBlueWorksOnGreenAndAfterTheRollback() {
        ProxyNode proxy = environment.proxy();
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        String userId = federatedUser(2);
        String username = SwitchyardEnvironment.TEST_FEDERATION_USERS.get(2);
        String password = environment.secrets().userPassword();
        String clientSecret = environment.secrets().clientSecret();
        ObjectNode representation = (ObjectNode) blue.admin().get(REALM_PATH + "/users/" + userId);
        representation.putArray("requiredActions").add("CONFIGURE_TOTP");
        blue.admin().put(REALM_PATH + "/users/" + userId, representation);

        Browser setUp = new Browser(proxy.publicUrl(), proxy.publicUrl());
        // Switchyard replicates the used codes (SINGLE_USE_PUT), so each login enters a code of a period that no earlier one used
        Set<Long> usedPeriods = new HashSet<>(List.of(Browser.period(System.currentTimeMillis())));
        setUp.login(username, password, clientSecret);
        usedPeriods.add(Browser.period(System.currentTimeMillis()));
        String secret = setUp.otpSecret();
        awaitDelivered();
        assertEquals(credential(blue, userId, "otp").get("id").asText(), credential(green, userId, "otp").get("id").asText(), "the OTP credential");
        assertEquals(0, green.admin().get(REALM_PATH + "/users/" + userId).get("requiredActions").size(), "the required action is done on GREEN");
        try {
            proxy.cutover("DRAINING_TO_GREEN");
            proxy.cutover("GREEN");
            JsonNode onGreen = new Browser(proxy.publicUrl(), proxy.publicUrl()).otpCode(Browser.unusedTotp(secret, usedPeriods))
                    .login(username, password, clientSecret);
            assertEquals(userId, Browser.claims(onGreen.get("access_token").asText()).get("sub").asText());

            awaitDelivered();
            proxy.cutover("DRAINING_TO_BLUE");
            proxy.cutover("BLUE");
            JsonNode onBlue = new Browser(proxy.publicUrl(), proxy.publicUrl()).otpCode(Browser.unusedTotp(secret, usedPeriods))
                    .login(username, password, clientSecret);
            assertEquals(userId, Browser.claims(onBlue.get("access_token").asText()).get("sub").asText());
        } finally {
            restoreBlue();
        }
    }

    /** Step 2: an administrator's required action and removed role mapping of a user without import reach GREEN without a login (L-24). */
    @Test
    void requiredActionAndRoleMappingReachGreenWithoutALogin() {
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        String userId = federatedUser(3);
        String path = REALM_PATH + "/users/" + userId;
        blue.admin().post(path + "/role-mappings/realm", List.of(blue.admin().get(REALM_PATH + "/roles/switchyard-user")));
        Await.until(SharedEnvironment.TIMEOUT, "the role mapping on GREEN", () -> realmRoles(green, userId).contains("switchyard-user"));

        ObjectNode representation = (ObjectNode) blue.admin().get(path);
        representation.putArray("requiredActions").add("VERIFY_EMAIL");
        blue.admin().put(path, representation);
        assertEquals(204, blue.admin().send("DELETE", path + "/role-mappings/realm",
                "[" + blue.admin().get(REALM_PATH + "/roles/switchyard-user") + "]").statusCode(), "the removed role mapping");
        awaitDelivered();
        assertEquals(List.of("VERIFY_EMAIL"), texts(green.admin().get(path).get("requiredActions")), "the required actions on GREEN");
        assertFalse(realmRoles(green, userId).contains("switchyard-user"), "the role mapping is gone on GREEN");
        assertEquals(realmRoles(blue, userId), realmRoles(green, userId), "the role mappings");
    }

    /**
     * Steps 3 and 4: a recovery code of a user without import used on BLUE fails on GREEN, and the label of the user's OTP credential, changed
     * without an event, shows on GREEN (L-8).
     */
    @Test
    void recoveryCodeUsedOnBlueFailsOnGreenAndAnOtpLabelChangeReachesGreen() {
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        String userId = federatedUser(4);
        String username = SwitchyardEnvironment.TEST_FEDERATION_USERS.get(4);
        String password = environment.secrets().userPassword();
        String clientSecret = environment.secrets().clientSecret();
        List<String> codes = List.of("FEDERATED1AAAA", "FEDERATED2BBBB", "FEDERATED3CCCC");
        createCredential(blue, userId, SharedEnvironment.recoveryCodes(codes));
        awaitDelivered();
        offerRecoveryCodes(true);
        try {
            new Browser(environment.publicUrl(), blue.baseUrl()).recoveryCode(codes.get(0)).login(username, password, clientSecret);
            awaitDelivered();
            assertEquals(2, remainingRecoveryCodes(green, userId), "the remaining codes on GREEN");
            assertThrows(IllegalStateException.class,
                    () -> new Browser(environment.publicUrl(), green.baseUrl()).recoveryCode(codes.get(0)).login(username, password, clientSecret),
                    "the used code on GREEN");
        } finally {
            offerRecoveryCodes(false);
        }

        String otpId = createCredential(blue, userId, SharedEnvironment.otp("federated-otp-secret", "totp", "First"));
        awaitDelivered();
        blue.admin().putText(REALM_PATH + "/users/" + userId + "/credentials/" + otpId + "/userLabel", "Second");
        Await.until(SharedEnvironment.TIMEOUT, "the label on GREEN", () -> "Second".equals(credential(green, userId, "otp").path("userLabel").asText()));
        assertEquals(credentialIds(blue, userId), credentialIds(green, userId), "the credentials in order");
    }

    /** Step 8: an administrator's removal of a user without import on BLUE leaves GREEN none of its local data or sessions (R-APL-11, D-115). */
    @Test
    void removalOfAUserWithoutImportReachesGreen() {
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        String userId = federatedUser(5);
        String path = REALM_PATH + "/users/" + userId;
        String sid = Browser.claims(login(blue, 5).get("refresh_token").asText()).get("sid").asText();
        setFirstName(blue, userId, "Frank");
        createCredential(blue, userId, SharedEnvironment.otp("removed-otp-secret", "totp", "Removed"));
        awaitDelivered();
        assertEquals("Frank", green.admin().get(path).path("firstName").asText());
        assertNotNull(session(green, userId, sid), "the session on GREEN");

        blue.admin().delete(path);
        awaitDelivered();
        String removal = "The test federation removes the user " + userId;
        assertTrue(blue.logs().contains(removal), "BLUE's administrator removes the user from the federation");
        assertFalse(green.logs().contains(removal), "GREEN's apply never calls the federation's removal");
        // the federation still has the user, so GREEN finds it with the federation's defaults and no local data
        assertEquals("Federated", green.admin().get(path).path("firstName").asText(), "the attribute is gone on GREEN");
        assertTrue(green.admin().get(path + "/credentials").isEmpty(), "the credentials are gone on GREEN");
        assertTrue(green.admin().get(path + "/sessions").isEmpty(), "the sessions are gone on GREEN");
    }

    /**
     * Step 9, R-RSY-1: a resync of a user without import heals GREEN, which holds stale federated data and a session that BLUE does not have,
     * from BLUE's federated storage and sessions.
     */
    @Test
    void resyncOfAUserWithoutImportHealsGreen() {
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        String userId = federatedUser(6);
        String path = REALM_PATH + "/users/" + userId;
        String sid = Browser.claims(login(blue, 6).get("refresh_token").asText()).get("sid").asText();
        setFirstName(blue, userId, "Fritz");
        awaitDelivered();
        assertEquals("Fritz", green.admin().get(path).path("firstName").asText());

        int now = (int) (System.currentTimeMillis() / 1000);
        String leftover = UUID.randomUUID().toString();
        SwitchyardPayload stale = new FederatedUserUpsert(userId, SwitchyardEnvironment.TEST_FEDERATION_ID, 0, Map.of("firstName", List.of("Stale")),
                List.of("VERIFY_EMAIL"), List.of(), List.of(), List.of(), Map.of(), List.of(), List.of(), List.of(), List.of(), null, null);
        SwitchyardPayload session = new SessionSync(leftover, userId, SwitchyardEnvironment.TEST_FEDERATION_USERS.get(6), "127.0.0.1",
                "openid-connect", false, now, now, Map.of(),
                List.of(new ClientSessionSnapshot(SwitchyardEnvironment.CLIENT_ID, null, null, now, now, Map.of())), null);
        assertEquals(204, apply(green, environment.secrets().switchyardSecret(), Sealing.batch(ClusterName.BLUE, "26.6.4", List.of(userId), List.of(leftover), null,
                List.of(stale, session), null, null)).statusCode());
        assertEquals("Stale", green.admin().get(path).path("firstName").asText(), "the stale attribute on GREEN");
        assertNotNull(session(green, userId, leftover), "the session that BLUE does not have");

        HttpResponse<String> response = blue.admin().send("POST", REALM_PATH + "/switchyard/resync", "{\"users\":[\"" + userId + "\"]}");
        assertEquals(202, response.statusCode(), response.body());
        awaitDelivered();
        assertEquals("Fritz", green.admin().get(path).path("firstName").asText(), "the attribute from BLUE");
        assertTrue(green.admin().get(path).get("requiredActions").isEmpty(), "the required actions from BLUE");
        assertNull(session(green, userId, leftover), "the resync removes the session BLUE does not have");
        assertNotNull(session(green, userId, sid), "the resync keeps BLUE's session");
    }

    /** D-111: each method of the user provider and the federated storage of both Keycloak versions is in a list. */
    @Test
    void everyStorageMethodIsInAList() {
        for (KeycloakNode node : List.of(environment.blueNode(), environment.greenNode())) {
            assertFalse(node.logs().contains("is in none of Switchyard's lists"), "an unlisted method");
        }
    }

    /** Step 5, R-SPI-58, L-21: an attribute that an extension sets through the user model, without an event, reaches GREEN. */
    @Test
    void writeThroughTheUserModelWithoutAnEventReachesGreen() {
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        TestUser user = createUser(blue);
        Await.until(SharedEnvironment.TIMEOUT, "the user on GREEN",
                () -> green.admin().send("GET", REALM_PATH + "/users/" + user.id(), "").statusCode() == 200);

        // an attribute of the user profile, which the admin API shows whatever the realm's policy for other attributes
        String value = "Set-" + UUID.randomUUID();
        int status = blue.admin().send("PUT", REALM_PATH + "/switchyard-test/users/" + user.id() + "/attributes/firstName", value).statusCode();
        assertEquals(204, status, "the test extension's write");
        assertEquals(value, blue.admin().get(REALM_PATH + "/users/" + user.id()).path("firstName").asText());

        Await.until(SharedEnvironment.TIMEOUT, "the attribute on GREEN",
                () -> value.equals(green.admin().get(REALM_PATH + "/users/" + user.id()).path("firstName").asText()));
    }

    /**
     * Step 6, R-SPI-1, D-100: a login on BLUE of a user whose data did not change sends its sessions and no user item, so a value that differs
     * only in GREEN's database survives it; a change on BLUE then overwrites it, which shows that the check would see a user item.
     */
    @Test
    void loginOfAnUnchangedUserSendsNoUserItem() {
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        TestUser user = createUser(blue);
        awaitDelivered();
        String firstName = "SQL";
        environment.queryGreenDatabase("UPDATE user_entity SET first_name = '" + firstName + "' WHERE id = '" + user.id() + "'");

        JsonNode tokens = new Browser(environment.publicUrl(), blue.baseUrl()).login(user.username(), user.password(), environment.secrets().clientSecret());
        String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
        awaitDelivered();
        assertNotNull(session(green, user.id(), sid), "the login's session on GREEN");
        assertEquals(firstName, greenFirstName(user), "a user item from the login overwrote GREEN's first name");

        ObjectNode change = JSON.createObjectNode().put("lastName", "Changed");
        assertEquals(204, blue.admin().send("PUT", REALM_PATH + "/users/" + user.id(), change.toString()).statusCode());
        Await.until(SharedEnvironment.TIMEOUT, "BLUE's first name on GREEN", () -> !firstName.equals(greenFirstName(user)));
    }

    private static String greenFirstName(TestUser user) {
        return environment.queryGreenDatabase("SELECT first_name FROM user_entity WHERE id = '" + user.id() + "'").trim();
    }

    /**
     * Step 7, second half, R-APL-27: GREEN on 26.8.0 or later stores verifiable credentials without the feature, and BLUE on an earlier
     * version, where Switchyard does not reach them, applies the rest of each item and logs a {@code WARN} with the user and the source's
     * version.
     */
    @Test
    void verifiableCredentialsFromGreenAreSkippedOnBlueWithAWarning() {
        E2eSettings settings = E2eSettings.load();
        assumeTrue(E2eSettings.atLeast(settings.greenVersion(), "26.8.0") && !E2eSettings.atLeast(settings.blueVersion(), "26.8.0"),
                "the warning needs GREEN on Keycloak 26.8.0 or later and BLUE before it, which run " + settings.greenVersion() + " and "
                        + settings.blueVersion());
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        TestUser user = createUser(blue);
        Await.until(SharedEnvironment.TIMEOUT, "the user on GREEN",
                () -> green.admin().send("GET", REALM_PATH + "/users/" + user.id(), "").statusCode() == 200);
        String federated = federatedUser(7);
        String scopeId = UUID.randomUUID().toString();

        for (String userId : List.of(user.id(), federated)) {
            String credentialId = post(green, "/users/" + userId + "/verifiable-credentials",
                    Map.of("clientScopeId", scopeId, "userAttributes", Map.of("email", List.of("vc@example.org"))));
            post(green, "/users/" + userId + "/issued-verifiable-credentials", Map.of("verifiableCredentialId", credentialId,
                    "clientId", SwitchyardEnvironment.CLIENT_ID, "expiresAt", System.currentTimeMillis() + 3_600_000));
        }
        awaitDelivered();

        for (String userId : List.of(user.id(), federated)) {
            String warning = "User " + userId + " has verifiable credentials on the source's Keycloak " + settings.greenVersion();
            Await.until(SharedEnvironment.TIMEOUT, "the warning on BLUE for " + userId, () -> blue.logs().contains(warning));
        }
        assertEquals("1", environment.queryGreenDatabase("select count(*) from user_ver_credential where user_id = '" + user.id() + "'").strip());
        assertEquals("1", environment.queryGreenDatabase("select count(*) from issued_ver_credential where user_id = '" + user.id() + "'").strip());
        assertEquals("1", environment.queryGreenDatabase("select count(*) from fed_user_ver_credential where user_id = '" + federated + "'").strip());
        assertEquals("1", environment.queryGreenDatabase("select count(*) from fed_issued_ver_credential where user_id = '" + federated + "'").strip());
    }

    private static String post(KeycloakNode node, String path, Map<String, Object> body) {
        try {
            HttpResponse<String> response = node.admin().send("POST", REALM_PATH + "/switchyard-test" + path, JSON.writeValueAsString(body));
            assertEquals(200, response.statusCode(), response.body());
            return JSON.readTree(response.body()).get("id").asText();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String federatedUser(int index) {
        return "f:" + SwitchyardEnvironment.TEST_FEDERATION_ID + ":" + SwitchyardEnvironment.TEST_FEDERATION_USERS.get(index);
    }

    private static JsonNode login(KeycloakNode node, int index) {
        return new Browser(environment.publicUrl(), node.baseUrl())
                .login(SwitchyardEnvironment.TEST_FEDERATION_USERS.get(index), environment.secrets().userPassword(), environment.secrets().clientSecret());
    }

    /**
     * Step 10, R-PRX-41, R-SPI-66: a batch with a new password hash, held in the proxy while GREEN is frozen, leaves no credential material in the
     * proxy's log; a graceful shutdown still logs its resync request, which heals GREEN. ItemCipherTest shows that the item's body hides it.
     */
    @Test
    void queuedBatchShowsNoCredentialMaterialAndItsShutdownLineStillHeals() {
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        TestUser user = createUser(blue);
        awaitDelivered();
        String password = "pw-" + UUID.randomUUID();
        green.pause();
        try {
            // the paused GREEN may still apply an in-flight batch after the unpause, so a first change takes the user's one delivery slot,
            // and the password change waits behind it in the queue, where the restart discards it unsent
            blue.admin().put(REALM_PATH + "/users/" + user.id(), Map.of("firstName", "Queued"));
            Await.until(SharedEnvironment.TIMEOUT, "the first change in flight to GREEN",
                    () -> environment.proxy().status().get("targets").get("GREEN").get("inFlight").asLong() > 0);
            blue.admin().put(REALM_PATH + "/users/" + user.id() + "/reset-password", Map.of("type", "password", "value", password, "temporary", false));
            Await.until(SharedEnvironment.TIMEOUT, "the password change queued for GREEN",
                    () -> environment.proxy().status().get("targets").get("GREEN").get("pending").asLong() > 0);
            String hash = JSON.readTree(environment.queryBlueDatabase("SELECT secret_data FROM credential WHERE user_id = '" + user.id()
                    + "' AND type = 'password'").trim()).get("value").asText();

            assertFalse(environment.proxy().logs().contains(hash), "the password hash in the proxy's log");

            environment.restartProxy();
            String line = environment.stoppedProxyLogs().lines().filter(l -> l.contains("Shutdown discarded queued") && l.contains(user.id())).findFirst()
                    .orElseThrow(() -> new AssertionError("no shutdown line for " + user.id() + "\n" + environment.stoppedProxyLogs()));
            assertFalse(environment.stoppedProxyLogs().contains(hash), "the password hash in the stopped proxy's log");
            green.unpause();
            awaitDelivered();
            assertThrows(IllegalStateException.class, () -> new Browser(environment.publicUrl(), green.baseUrl()).login(user.username(), password,
                    environment.secrets().clientSecret()), "GREEN missed the discarded batch");

            HttpResponse<String> response = blue.admin().send("POST", REALM_PATH + "/switchyard/resync", line.substring(line.indexOf("to resync, send ") + 16));
            assertEquals(202, response.statusCode(), response.body());
            awaitDelivered();
            new Browser(environment.publicUrl(), green.baseUrl()).login(user.username(), password, environment.secrets().clientSecret());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        } finally {
            green.unpause();
        }
    }

    /**
     * Step 11, R-APL-22, R-APL-23: a batch sealed with another key, or with an item whose clear fields do not match its body, is rejected with
     * the batch's key ID and one WARN line, and none of its items is applied.
     */
    @Test
    void batchOfAnotherKeyOrWithAMovedItemAppliesNothing() {
        KeycloakNode green = environment.greenNode();
        TestUser user = createUser(environment.blueNode());
        awaitDelivered();
        String path = REALM_PATH + "/users/" + user.id();
        List<SwitchyardPayload> items = List.of(
                new UserUpsert(user.id(), null, null, null, "Changed", null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                        null, null, null),
                new UserLogout(user.id()));
        byte[] other = new byte[32];
        new java.security.SecureRandom().nextBytes(other);
        String otherKey = java.util.Base64.getEncoder().encodeToString(other);
        SwitchyardBatch foreign = Sealing.batch(otherKey, ClusterName.BLUE, "26.6.4", List.of(user.id()), List.of(), null, items, null, null);

        HttpResponse<String> response = apply(green, environment.secrets().switchyardSecret(), foreign);
        assertEquals(422, response.statusCode(), response.body());
        assertTrue(response.body().contains("keyId " + foreign.keyId()) && response.body().contains("\"item\":0"), response.body());
        Await.until(SharedEnvironment.TIMEOUT, "the WARN line with the batch and its key ID", () -> green.logs().lines()
                .anyMatch(l -> l.contains("WARN") && l.contains(foreign.batchId().toString()) && l.contains(foreign.keyId())));

        SwitchyardBatch sealed = Sealing.batch(ClusterName.BLUE, "26.6.4", List.of(user.id()), List.of(), null, items, null, null);
        SwitchyardItem moved = sealed.items().get(1);
        List<SwitchyardItem> tampered = List.of(sealed.items().get(0),
                new SwitchyardItem(moved.type(), ClearFields.of(new UserLogout(UUID.randomUUID().toString())), moved.nonce(), moved.body()));
        SwitchyardBatch movedBatch = new SwitchyardBatch(sealed.schemaVersion(), sealed.batchId(), sealed.sourceCluster(), sealed.sourceVersion(),
                sealed.keyId(), sealed.realm(), sealed.createdAt(), sealed.userIds(), sealed.sessionIds(), sealed.singleUseKeys(), tampered, null, null);
        response = apply(green, environment.secrets().switchyardSecret(), movedBatch);
        assertEquals(422, response.statusCode(), response.body());
        assertTrue(response.body().contains("\"item\":1"), response.body());
        assertEquals("Test", green.admin().get(path).get("firstName").asText(), "the first item, which authenticates, is not applied either");

        assertEquals(204, apply(green, environment.secrets().switchyardSecret(), sealed).statusCode());
        assertEquals("Changed", green.admin().get(path).get("firstName").asText());
    }

    private static void setFirstName(KeycloakNode node, String userId, String value) {
        int status = node.admin().send("PUT", REALM_PATH + "/switchyard-test/users/" + userId + "/attributes/firstName", value).statusCode();
        assertEquals(204, status, "the test extension's write");
    }

    /** Stores a credential through the test extension, as the admin API cannot create one other than a password; returns its ID. */
    private static String createCredential(KeycloakNode node, String userId, Map<String, Object> credential) {
        try {
            HttpResponse<String> response = node.admin().send("POST", REALM_PATH + "/switchyard-test/users/" + userId + "/credentials",
                    JSON.writeValueAsString(credential));
            assertEquals(200, response.statusCode(), response.body());
            return JSON.readTree(response.body()).get("id").asText();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> credentialIds(KeycloakNode node, String userId) {
        return node.admin().get(REALM_PATH + "/users/" + userId + "/credentials").findValuesAsText("id");
    }

    private static List<String> realmRoles(KeycloakNode node, String userId) {
        return node.admin().get(REALM_PATH + "/users/" + userId + "/role-mappings/realm").findValuesAsText("name").stream().sorted().toList();
    }

    private static List<String> texts(JsonNode array) {
        List<String> texts = new ArrayList<>();
        array.forEach(element -> texts.add(element.asText()));
        return texts;
    }

    private static void offerRecoveryCodes(boolean enabled) {
        SharedEnvironment.offerRecoveryCodes(List.of(environment.blueNode(), environment.greenNode()), enabled);
    }

    private static void restoreBlue() {
        ProxyNode proxy = environment.proxy();
        awaitDelivered();
        String mode = proxy.status().get("mode").asText();
        if (mode.equals("GREEN")) {
            proxy.cutover("DRAINING_TO_BLUE");
        }
        if (!mode.equals("BLUE")) {
            proxy.cutover("BLUE");
        }
    }
}
