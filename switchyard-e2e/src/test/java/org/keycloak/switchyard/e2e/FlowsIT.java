// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitNoBacklog;
import static org.keycloak.switchyard.e2e.SharedEnvironment.clients;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.holdInDatabase;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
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
            awaitNoBacklog();
            List<String> both = List.of(SwitchyardEnvironment.CLIENT_ID, CONSENT_CLIENT).stream().sorted().toList();
            assertEquals(both, clients(green, user.id(), sid), "the client sessions on GREEN before the reuse");

            Browser app = browser(blue);
            app.refresh(refreshToken, clientSecret);
            assertThrows(IllegalStateException.class, () -> app.refresh(refreshToken, clientSecret), "the reuse beyond the allowed reuse");
            awaitNoBacklog();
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

    /** Step 2: a device authorization started on {@code BLUE} is approved and redeemed on {@code GREEN} while draining (R-SPI-34, R-APL-17). */
    @Test
    void deviceAuthorizedOnBlueIsApprovedAndPolledOnGreen() {
        ProxyNode proxy = environment.proxy();
        KeycloakNode blue = environment.blueNode();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(blue);
        JsonNode device = browser(blue).client(DEVICE_CLIENT).deviceAuthorization(clientSecret);
        awaitNoBacklog();

        proxy.cutover("DRAINING_TO_GREEN");
        try {
            Browser browser = new Browser(environment.publicUrl(), environment.publicUrl()).client(DEVICE_CLIENT);
            browser.approveDevice(device.get("verification_uri_complete").asText(), user.username(), user.password());
            JsonNode tokens = browser.pollDevice(device.get("device_code").asText(), clientSecret);
            assertNotNull(tokens.get("access_token"));
            String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
            assertNotNull(session(environment.greenNode(), user.id(), sid), "the device's session on GREEN");
        } finally {
            awaitNoBacklog();
            proxy.cutover("BLUE");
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
        awaitNoBacklog();
        assertTrue(browser(green).active(accessToken, clientSecret), "the token on GREEN before the revocation");

        new Browser(environment.publicUrl(), environment.publicUrl()).revokeAccessToken(accessToken, clientSecret);
        awaitNoBacklog();
        assertFalse(browser(blue).active(accessToken, clientSecret), "the token on BLUE");
        assertFalse(browser(green).active(accessToken, clientSecret), "the token on GREEN");
    }

    /** Step 4: a recovery code used in a login on {@code BLUE} is rejected on {@code GREEN} (R-SPI-37, D-49). */
    @Test
    void recoveryCodeUsedOnBlueIsRejectedOnGreen() throws JsonProcessingException {
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        String clientSecret = environment.secrets().clientSecret();
        List<String> codes = List.of("RECOVERY1AAAA", "RECOVERY2BBBB", "RECOVERY3CCCC");
        TestUser user = createUser(blue, recoveryCodes(codes));
        awaitNoBacklog();
        offerRecoveryCodes(true);
        try {
            browser(blue).recoveryCode(codes.get(0)).login(user.username(), user.password(), clientSecret);
            awaitNoBacklog();
            assertEquals(2, new ObjectMapper().readTree(recoveryCodeData(blue, user.id())).get("remainingCodes").asInt(), "the remaining codes on BLUE");
            assertEquals(recoveryCodeData(blue, user.id()), recoveryCodeData(green, user.id()), "the remaining codes on GREEN");
            assertThrows(IllegalStateException.class,
                    () -> browser(green).recoveryCode(codes.get(0)).login(user.username(), user.password(), clientSecret), "the used code on GREEN");
        } finally {
            offerRecoveryCodes(false);
        }
    }

    // The stored form of recovery codes, as Keycloak's RecoveryAuthnCodesCredentialModel writes it
    private static Map<String, Object> recoveryCodes(List<String> codes) {
        List<Map<String, Object>> hashed = new ArrayList<>();
        try {
            for (int i = 0; i < codes.size(); i++) {
                byte[] hash = MessageDigest.getInstance("SHA-512").digest(codes.get(i).getBytes(StandardCharsets.UTF_8));
                hashed.add(Map.of("number", i + 1, "encodedHashedValue", Base64.getEncoder().encodeToString(hash)));
            }
            ObjectMapper mapper = new ObjectMapper();
            return Map.of("type", "recovery-authn-codes",
                    "credentialData", mapper.writeValueAsString(Map.of("algorithm", "SHA-512", "remaining", codes.size(), "total", codes.size())),
                    "secretData", mapper.writeValueAsString(Map.of("codes", hashed)));
        } catch (NoSuchAlgorithmException | JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String recoveryCodeData(KeycloakNode node, String userId) {
        for (JsonNode credential : node.admin().get(SharedEnvironment.REALM_PATH + "/users/" + userId + "/credentials")) {
            if (credential.get("type").asText().equals("recovery-authn-codes")) {
                return credential.get("credentialData").asText();
            }
        }
        return null;
    }

    // The browser flow's recovery code form is disabled by default; configuration is not replicated, so each cluster gets it
    private static void offerRecoveryCodes(boolean enabled) {
        String executions = SharedEnvironment.REALM_PATH + "/authentication/flows/browser/executions";
        for (KeycloakNode node : List.of(environment.blueNode(), environment.greenNode())) {
            for (JsonNode execution : node.admin().get(executions)) {
                if ("auth-recovery-authn-code-form".equals(execution.path("providerId").asText())) {
                    ((ObjectNode) execution).put("requirement", enabled ? "ALTERNATIVE" : "DISABLED");
                    node.admin().put(executions, execution);
                }
            }
        }
    }

    /** Step 5: the proxy holds a refresh while a queued batch names its session, because GREEN's apply waits on a row lock (R-PRX-19 … R-PRX-22). */
    @Test
    void refreshIsHeldWhileABatchForItsSessionIsQueued() throws InterruptedException {
        ProxyNode proxy = environment.proxy();
        KeycloakNode blue = environment.blueNode();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(blue);
        JsonNode tokens = browser(blue).login(user.username(), user.password(), clientSecret);
        String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
        awaitNoBacklog();
        Thread.sleep(1100); // the session's last refresh is in seconds, so the apply must change it

        proxy.cutover("DRAINING_TO_GREEN");
        JsonNode before = proxy.status().get("targets").get("GREEN");
        CompletableFuture<String> lock = holdInDatabase(environment::queryGreenDatabase,
                "SELECT 1 FROM offline_user_session WHERE user_session_id = '" + sid + "' FOR UPDATE", "1.5");
        try {
            String refreshToken = browser(blue).refresh(tokens.get("refresh_token").asText(), clientSecret).get("refresh_token").asText();
            JsonNode refreshed = new Browser(environment.publicUrl(), environment.publicUrl()).refresh(refreshToken, clientSecret);
            assertNotNull(refreshed.get("access_token"));
        } finally {
            lock.join();
            awaitNoBacklog();
            proxy.cutover("BLUE");
        }
        JsonNode after = proxy.status().get("targets").get("GREEN");
        assertEquals(before.get("held").asLong() + 1, after.get("held").asLong(), "held requests");
        assertEquals(before.get("holdTimeouts").asLong(), after.get("holdTimeouts").asLong(), "timed-out holds");
        assertEquals(before.get("holdOverflows").asLong(), after.get("holdOverflows").asLong(), "overflowed holds");
        assertEquals(before.get("failed").asLong(), after.get("failed").asLong(), "failed batches");
    }

    /** Step 6: a logout on {@code BLUE} that races a refresh of the same session on {@code GREEN} while draining (R-PRX-24 … R-PRX-27). */
    @Test
    void sessionLoggedOutOnBlueWhileRefreshedOnGreenIsGoneEverywhere() {
        ProxyNode proxy = environment.proxy();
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
        awaitNoBacklog();

        proxy.cutover("DRAINING_TO_GREEN");
        try {
            for (Login login : logins) {
                CompletableFuture<Void> refresh = CompletableFuture.runAsync(() -> {
                    try {
                        browser(green).refresh(login.refreshToken(), clientSecret);
                    } catch (RuntimeException e) {
                        // the logout may reach GREEN first, which then rejects the token
                    }
                });
                CompletableFuture<Void> logout = CompletableFuture.runAsync(() -> browser(blue).logout(login.refreshToken(), clientSecret));
                CompletableFuture.allOf(refresh, logout).join();
            }
            awaitNoBacklog();
            for (Login login : logins) {
                assertNull(session(blue, user.id(), login.sid()), "the session " + login.sid() + " on BLUE");
                assertNull(session(green, user.id(), login.sid()), "the session " + login.sid() + " on GREEN");
            }
        } finally {
            awaitNoBacklog();
            proxy.cutover("BLUE");
        }
    }
}
