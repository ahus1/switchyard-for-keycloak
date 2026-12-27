// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.clients;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.holdInDatabase;
import static org.keycloak.switchyard.e2e.SharedEnvironment.remainingRecoveryCodes;
import static org.keycloak.switchyard.e2e.SharedEnvironment.scrape;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * The flows of the multi-node milestone in the shared environment (R-E2E-6); each task adds the steps it makes pass.
 */
class FlowsIT {

    private static final int RUNS = 20;

    private static final String DEVICE_CLIENT = "switchyard-device";

    private static final String CONSENT_CLIENT = "switchyard-consent";

    private static final String CIBA_CLIENT = "switchyard-ciba";

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    private record Login(String sid, String refreshToken) {
    }

    private static Browser browser(KeycloakNode node) {
        return new Browser(environment.publicUrl(), node.baseUrl());
    }

    /** Step 1: a refresh token reused beyond its allowed reuse on {@code BLUE} detaches only its client's session on {@code GREEN} (R-SPI-33, R-APL-16). */
    @Test
    void refreshTokenReusedBeyondItsAllowedReuseDetachesItsClientSessionOnGreen() {
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(blue);
        rotateRefreshTokens(true);
        try {
            Browser browser = browser(blue);
            String refreshToken = browser.login(user.username(), user.password(), clientSecret).get("refresh_token").asText();
            browser.client(CONSENT_CLIENT).redeem(Browser.codeOf(browser.authorizeWithSso()), clientSecret);
            String sid = Browser.claims(refreshToken).get("sid").asText();
            awaitDelivered();
            List<String> both = List.of(SwitchyardEnvironment.CLIENT_ID, CONSENT_CLIENT).stream().sorted().toList();
            assertEquals(both, clients(green, user.id(), sid), "the client sessions on GREEN before the reuse");

            Browser app = browser(blue);
            app.refresh(refreshToken, clientSecret);
            assertThrows(IllegalStateException.class, () -> app.refresh(refreshToken, clientSecret), "the reuse beyond the allowed reuse");
            awaitDelivered();
            assertEquals(List.of(CONSENT_CLIENT), clients(blue, user.id(), sid), "the client sessions on BLUE");
            assertEquals(List.of(CONSENT_CLIENT), clients(green, user.id(), sid), "the client sessions on GREEN");
        } finally {
            rotateRefreshTokens(false);
        }
    }

    // The realm is configured on each cluster, as configuration is not replicated
    private static void rotateRefreshTokens(boolean enabled) {
        for (KeycloakNode node : List.of(environment.blueNode(), environment.greenNode())) {
            node.admin().put(SharedEnvironment.REALM_PATH, Map.of("revokeRefreshToken", enabled, "refreshTokenMaxReuse", 0));
        }
    }

    /**
     * R-TST-13: with refresh token rotation on and no reuse, the latest token works on each cluster after a switch and a rollback, and a token
     * used on the other cluster is refused there; a second sign-in shows the refusal on GREEN, as a refused reuse detaches the client's session.
     */
    @Test
    void rotatedRefreshTokensSurviveASwitchAndARollback() throws InterruptedException {
        ControllerNode controller = environment.controller();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(environment.blueNode());
        Browser chain = new Browser(environment.publicUrl(), environment.publicUrl());
        Browser other = new Browser(environment.publicUrl(), environment.publicUrl());
        rotateRefreshTokens(true);
        try {
            String first = chain.login(user.username(), user.password(), clientSecret).get("refresh_token").asText();
            String second = chain.refresh(first, clientSecret).get("refresh_token").asText();
            String otherFirst = other.login(user.username(), user.password(), clientSecret).get("refresh_token").asText();
            nextSecond();
            other.refresh(otherFirst, clientSecret);
            awaitDelivered();

            controller.cutover("GREEN");
            String third = chain.refresh(second, clientSecret).get("refresh_token").asText();
            reuseRefused(other, otherFirst, clientSecret, environment.greenNode(), user, "the token used on BLUE, on GREEN");
            awaitDelivered();

            controller.cutover("BLUE");
            nextSecond();
            assertNotNull(chain.refresh(third, clientSecret).get("refresh_token"), "the latest token on BLUE");
            reuseRefused(chain, second, clientSecret, environment.blueNode(), user, "the token used on GREEN, on BLUE");
        } finally {
            awaitDelivered();
            if (!"BLUE".equals(controller.status().get("mode").asText())) {
                controller.cutover("BLUE");
            }
            rotateRefreshTokens(false);
        }
    }

    // Keycloak takes a used token for the current one when it was issued in the second of the client session's last refresh
    private static void nextSecond() throws InterruptedException {
        Thread.sleep(1100);
    }

    // Keycloak refuses a reuse beyond the allowed reuse with invalid_grant and detaches the client's session, which tells it from other refusals
    private static void reuseRefused(Browser browser, String refreshToken, String clientSecret, KeycloakNode node, TestUser user, String what) {
        String sid = Browser.claims(refreshToken).get("sid").asText();
        assertEquals(List.of(SwitchyardEnvironment.CLIENT_ID), clients(node, user.id(), sid), what + ": the client session before");
        IllegalStateException refusal = assertThrows(IllegalStateException.class, () -> browser.refresh(refreshToken, clientSecret), what);
        assertTrue(refusal.getMessage().startsWith("Token request returned 400") && refusal.getMessage().contains("invalid_grant"), what + ": " + refusal.getMessage());
        assertEquals(List.of(), clients(node, user.id(), sid), what + ": the client session after");
    }

    /** Step 2: a device authorization started on {@code BLUE} is approved and redeemed on {@code GREEN} while draining (R-SPI-34, R-APL-17). */
    @Test
    void deviceAuthorizedOnBlueIsApprovedAndPolledOnGreen() {
        ControllerNode controller = environment.controller();
        KeycloakNode blue = environment.blueNode();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(blue);
        JsonNode device = browser(blue).client(DEVICE_CLIENT).deviceAuthorization(clientSecret);
        awaitDelivered();

        controller.cutover("GREEN", Duration.ofMinutes(10));
        try {
            Browser browser = new Browser(environment.publicUrl(), environment.publicUrl()).client(DEVICE_CLIENT);
            browser.approveDevice(device.get("verification_uri_complete").asText(), user.username(), user.password());
            JsonNode tokens = browser.pollDevice(device.get("device_code").asText(), clientSecret);
            assertNotNull(tokens.get("access_token"));
            String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
            assertNotNull(session(environment.greenNode(), user.id(), sid), "the device's session on GREEN");
        } finally {
            awaitDelivered();
            controller.cutover("BLUE");
        }
    }

    /** Step 3: an access token revoked through the proxy is inactive on {@code GREEN} (R-SPI-34, R-SPI-41, R-APL-17). */
    @Test
    void accessTokenRevokedThroughTheProxyIsInactiveOnGreen() {
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(blue);
        String accessToken = browser(blue).login(user.username(), user.password(), clientSecret).get("access_token").asText();
        awaitDelivered();
        assertTrue(browser(green).active(accessToken, clientSecret), "the token on GREEN before the revocation");

        new Browser(environment.publicUrl(), environment.publicUrl()).revokeAccessToken(accessToken, clientSecret);
        awaitDelivered();
        assertFalse(browser(blue).active(accessToken, clientSecret), "the token on BLUE");
        assertFalse(browser(green).active(accessToken, clientSecret), "the token on GREEN");
    }

    /** Step 4: a recovery code used in a login on {@code BLUE} is rejected on {@code GREEN}; the wrapped user provider captures the used code (R-SPI-46, D-49). */
    @Test
    void recoveryCodeUsedOnBlueIsRejectedOnGreen() {
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        String clientSecret = environment.secrets().clientSecret();
        List<String> codes = List.of("RECOVERY1AAAA", "RECOVERY2BBBB", "RECOVERY3CCCC");
        TestUser user = createUser(blue, SharedEnvironment.recoveryCodes(codes));
        awaitDelivered();
        offerRecoveryCodes(true);
        try {
            browser(blue).recoveryCode(codes.get(0)).login(user.username(), user.password(), clientSecret);
            awaitDelivered();
            assertEquals(2, remainingRecoveryCodes(blue, user.id()), "the remaining codes on BLUE");
            assertEquals(2, remainingRecoveryCodes(green, user.id()), "the remaining codes on GREEN");
            assertThrows(IllegalStateException.class,
                    () -> browser(green).recoveryCode(codes.get(0)).login(user.username(), user.password(), clientSecret), "the used code on GREEN");
        } finally {
            offerRecoveryCodes(false);
        }
    }

    private static void offerRecoveryCodes(boolean enabled) {
        SharedEnvironment.offerRecoveryCodes(List.of(environment.blueNode(), environment.greenNode()), enabled);
    }

    /** Step 5: the proxy holds a refresh while a queued batch names its session, because GREEN's apply waits on a row lock (R-PRX-19 … R-PRX-22). */
    @Test
    void refreshIsHeldWhileABatchForItsSessionIsQueued() throws InterruptedException {
        ControllerNode controller = environment.controller();
        KeycloakNode blue = environment.blueNode();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(blue);
        JsonNode tokens = browser(blue).login(user.username(), user.password(), clientSecret);
        String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
        awaitDelivered();
        Thread.sleep(1100); // the session's last refresh is in seconds, so the apply must change it

        controller.cutover("GREEN", Duration.ofMinutes(10));
        JsonNode before;
        try {
            controller.awaitMode("DRAINING_TO_GREEN");
            before = controller.status().get("targets").get("GREEN");
            CompletableFuture<String> lock = holdInDatabase(environment::queryGreenDatabase,
                    "SELECT 1 FROM offline_user_session WHERE user_session_id = '" + sid + "' FOR UPDATE", "1.5");
            try {
                String refreshToken = browser(blue).refresh(tokens.get("refresh_token").asText(), clientSecret).get("refresh_token").asText();
                JsonNode refreshed = new Browser(environment.publicUrl(), environment.publicUrl()).refresh(refreshToken, clientSecret);
                assertNotNull(refreshed.get("access_token"));
            } finally {
                lock.join();
                awaitDelivered();
            }
        } finally {
            controller.cutover("BLUE");
        }
        Await.until(Duration.ofSeconds(15), "the proxy reports the held request",
                () -> controller.status().path("targets").path("GREEN").path("held").asLong() >= before.path("held").asLong() + 1);
        JsonNode after = controller.status().get("targets").get("GREEN");
        assertEquals(before.get("held").asLong() + 1, after.get("held").asLong(), "held requests");
        assertEquals(before.get("holdTimeouts").asLong(), after.get("holdTimeouts").asLong(), "timed-out holds");
        assertEquals(before.get("holdOverflows").asLong(), after.get("holdOverflows").asLong(), "overflowed holds");
        assertEquals(before.get("failed").asLong(), after.get("failed").asLong(), "failed batches");
    }

    /** Step 6: a logout on {@code BLUE} that races a refresh of the same session on {@code GREEN} while draining (R-PRX-24 … R-PRX-27). */
    @Test
    void sessionLoggedOutOnBlueWhileRefreshedOnGreenIsGoneEverywhere() {
        ControllerNode controller = environment.controller();
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(blue);

        List<Login> logins = new ArrayList<>();
        for (int i = 0; i < RUNS; i++) {
            JsonNode tokens = browser(blue).login(user.username(), user.password(), clientSecret);
            String refreshToken = tokens.get("refresh_token").asText();
            logins.add(new Login(Browser.claims(refreshToken).get("sid").asText(), refreshToken));
        }
        awaitDelivered();

        String syncs = "switchyard_capture_items_total{state=\"RECORDING\",type=\"SESSION_SYNC\"";
        double syncsBefore = scrape(green, syncs);
        controller.cutover("GREEN", Duration.ofMinutes(10));
        try {
            for (Login login : logins) {
                CompletableFuture<Void> refresh = CompletableFuture.runAsync(() -> {
                    try {
                        browser(green).refresh(login.refreshToken(), clientSecret);
                    } catch (IllegalStateException e) {
                        // the logout may reach GREEN first, which then rejects the token, and only so (R-TST-14)
                        assertTrue(e.getMessage().startsWith("Token request returned 400") && e.getMessage().contains("invalid_grant"), e.getMessage());
                    }
                });
                CompletableFuture<Void> logout = CompletableFuture.runAsync(() -> browser(blue).logout(login.refreshToken(), clientSecret));
                CompletableFuture.allOf(refresh, logout).join();
            }
            awaitDelivered();
            assertTrue(scrape(green, syncs) > syncsBefore, "at least one refresh on GREEN won its race and sent its batch");
            for (Login login : logins) {
                assertNull(session(blue, user.id(), login.sid()), "the session " + login.sid() + " on BLUE");
                assertNull(session(green, user.id(), login.sid()), "the session " + login.sid() + " on GREEN");
            }
        } finally {
            awaitDelivered();
            controller.cutover("BLUE");
        }
    }

    /**
     * Step 7: a login through the proxy, which trusts no proxy here, records the address that connected to the proxy, not the proxy's own, and
     * the URLs that {@code BLUE} builds carry the public host and protocol (R-PRX-61, R-TST-4).
     */
    @Test
    void loginThroughTheProxyRecordsTheClientsAddressAndPublicUrls() {
        KeycloakNode blue = environment.blueNode();
        TestUser user = createUser(blue);
        JsonNode tokens = new Browser(environment.publicUrl(), environment.publicUrl()).login(user.username(), user.password(),
                environment.secrets().clientSecret());
        JsonNode claims = Browser.claims(tokens.get("access_token").asText());
        assertEquals(environment.publicUrl() + "/realms/" + SwitchyardEnvironment.REALM, claims.get("iss").asText());

        var networks = environment.proxy().container().getContainerInfo().getNetworkSettings().getNetworks().values();
        String address = session(blue, user.id(), claims.get("sid").asText()).get("ipAddress").asText();
        assertTrue(networks.stream().noneMatch(network -> address.equals(network.getIpAddress())), "the proxy's own address: " + address);
        assertTrue(networks.stream().anyMatch(network -> address.equals(network.getGateway())), "the address that connected to the proxy: " + address);
    }

    /** Step 8: a device's poll is held while the batch with its approval on {@code BLUE} is queued for {@code GREEN} (R-PRX-64, R-TST-4). */
    @Test
    void devicePollIsHeldWhileItsApprovalIsQueued() {
        KeycloakNode blue = environment.blueNode();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(blue);
        JsonNode device = browser(blue).client(DEVICE_CLIENT).deviceAuthorization(clientSecret);
        JsonNode tokens = heldWhileGreenIsPaused(
                () -> browser(blue).client(DEVICE_CLIENT).approveDevice(device.get("verification_uri_complete").asText(), user.username(), user.password()),
                () -> publicBrowser().client(DEVICE_CLIENT).pollDevice(device.get("device_code").asText(), clientSecret));
        assertEquals(user.id(), Browser.claims(tokens.get("access_token").asText()).get("sub").asText());
    }

    /** Step 9: a CIBA poll is held while the batch with its approval on {@code BLUE} is queued for {@code GREEN} (R-PRX-65, R-TST-4). */
    @Test
    void cibaPollIsHeldWhileItsApprovalIsQueued() {
        KeycloakNode blue = environment.blueNode();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(blue);
        String authReqId = browser(blue).client(CIBA_CLIENT).cibaAuthentication(user.username(), clientSecret).get("auth_req_id").asText();
        String channelToken = environment.cibaToken(user.username());
        JsonNode tokens = heldWhileGreenIsPaused(
                () -> browser(blue).approveCiba(channelToken),
                () -> publicBrowser().client(CIBA_CLIENT).pollCiba(authReqId, clientSecret));
        assertEquals(user.id(), Browser.claims(tokens.get("access_token").asText()).get("sub").asText());
    }

    /** Step 10: the admin API's read of a user is held while a change of that user on {@code BLUE} is queued for {@code GREEN} (R-PRX-66, R-TST-4). */
    @Test
    void adminReadOfAUserIsHeldWhileItsChangeIsQueued() {
        KeycloakNode blue = environment.blueNode();
        TestUser user = createUser(blue);
        String userPath = SharedEnvironment.REALM_PATH + "/users/" + user.id();
        String adminToken = environment.greenNode().admin().token();
        JsonNode read = heldWhileGreenIsPaused(
                () -> blue.admin().put(userPath, Map.of("firstName", "Held")),
                () -> publicBrowser().bearerGet("/admin/realms" + userPath, adminToken));
        assertEquals("Held", read.get("firstName").asText());
    }

    /** Step 11: the admin console's extension's read of a user's roles is held while their change on {@code BLUE} is queued (R-PRX-66, R-TST-4). */
    @Test
    void adminConsoleReadOfAUsersRolesIsHeldWhileTheirChangeIsQueued() {
        KeycloakNode blue = environment.blueNode();
        TestUser user = createUser(blue);
        String role = "switchyard-auditor";
        JsonNode representation = blue.admin().get(SharedEnvironment.REALM_PATH + "/roles/" + role);
        String adminToken = environment.greenNode().admin().token();
        JsonNode roles = heldWhileGreenIsPaused(
                () -> blue.admin().post(SharedEnvironment.REALM_PATH + "/users/" + user.id() + "/role-mappings/realm", List.of(representation)),
                () -> publicBrowser().bearerGet("/admin/realms" + SharedEnvironment.REALM_PATH + "/ui-ext/effective-roles-all/users/" + user.id(), adminToken));
        List<String> names = new ArrayList<>();
        roles.forEach(effective -> names.add(effective.get("name").asText()));
        assertTrue(names.contains(role), "the user's effective roles on GREEN: " + names);
    }

    /** Step 12: a request with a user's access token is held while a change of that user on {@code BLUE} is queued (R-PRX-67, R-TST-4). */
    @Test
    void bearerRequestIsHeldWhileItsUsersChangeIsQueued() {
        KeycloakNode blue = environment.blueNode();
        TestUser user = createUser(blue);
        String accessToken = browser(blue).login(user.username(), user.password(), environment.secrets().clientSecret()).get("access_token").asText();
        JsonNode userInfo = heldWhileGreenIsPaused(
                () -> blue.admin().put(SharedEnvironment.REALM_PATH + "/users/" + user.id(), Map.of("firstName", "Held")),
                () -> publicBrowser().bearerGet("/realms/" + SwitchyardEnvironment.REALM + "/protocol/openid-connect/userinfo", accessToken));
        assertEquals("Held", userInfo.get("given_name").asText());
    }

    private static Browser publicBrowser() {
        return new Browser(environment.publicUrl(), environment.publicUrl());
    }

    /**
     * Cuts over to {@code GREEN} and pauses it, makes the change on {@code BLUE}, whose batch then waits for {@code GREEN}, sends the request
     * through the proxy, and unpauses {@code GREEN} well within the hold's timeout; the proxy must hold the request until the batch is applied.
     */
    private static <T> T heldWhileGreenIsPaused(Runnable changeOnBlue, Supplier<T> throughProxy) {
        ControllerNode controller = environment.controller();
        KeycloakNode green = environment.greenNode();
        awaitDelivered();
        controller.cutover("GREEN", Duration.ofMinutes(10));
        JsonNode before = controller.status().get("targets").get("GREEN");
        T result;
        try {
            CompletableFuture<T> request;
            green.pause();
            try {
                changeOnBlue.run();
                request = CompletableFuture.supplyAsync(throughProxy);
                Thread.sleep(500);
                assertFalse(request.isDone(), "the request is answered while GREEN is paused");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            } finally {
                green.unpause();
            }
            result = request.join();
        } finally {
            awaitDelivered();
            controller.cutover("BLUE");
        }
        Await.until(Duration.ofSeconds(15), "the proxy reports the held request",
                () -> controller.status().path("targets").path("GREEN").path("held").asLong() >= before.path("held").asLong() + 1);
        JsonNode after = controller.status().get("targets").get("GREEN");
        assertEquals(before.get("held").asLong() + 1, after.get("held").asLong(), "held requests");
        assertEquals(before.get("holdTimeouts").asLong(), after.get("holdTimeouts").asLong(), "timed-out holds");
        assertEquals(before.get("failed").asLong(), after.get("failed").asLong(), "failed batches");
        return result;
    }
}
