// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.remainingRecoveryCodes;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * {@code GREEN} runs with Keycloak's {@code stateless} feature, which disables the user cache, and captures after the switch to
 * {@code GREEN}, while {@code BLUE} applies (R-E2E-7, D-48).
 * <p>
 * Only the Maven profile {@code extended} runs it (D-50).
 */
class StatelessIT {

    private static SwitchyardEnvironment environment;
    private static String clientSecret;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(() -> environment == null ? "no environment" : environment.diagnostics());

    @BeforeAll
    static void start() {
        environment = SwitchyardEnvironment.startWithProxy();
        environment.cloneBlueDatabase();
        // 26.8.2 requires a cluster name with stateless and embedded Infinispan (SC-3)
        environment.startStatelessGreen(Map.of("KC_CACHE_EMBEDDED_CLUSTER_NAME", "switchyard-green"));
        clientSecret = environment.secrets().clientSecret();
        SharedEnvironment.offerRecoveryCodes(List.of(environment.blueNode(), environment.greenNode()), true);
        awaitNoBacklog();
        environment.proxy().cutover("DRAINING_TO_GREEN");
        awaitNoBacklog();
        environment.proxy().cutover("GREEN");
    }

    @AfterAll
    static void stop() {
        if (environment != null) {
            environment.close();
        }
    }

    private static void awaitNoBacklog() {
        SharedEnvironment.awaitNoBacklog(environment);
    }

    private static Browser browser(KeycloakNode node) {
        return new Browser(environment.publicUrl(), node.baseUrl());
    }

    /** R-SPI-40, D-45: GREEN finds no user cache and says so once. */
    @Test
    void greenLogsThatItsUserCacheIsDisabled() {
        String logs = environment.greenNode().logs();
        assertTrue(logs.contains("Keycloak's user cache is disabled"), "the INFO line on GREEN");
        assertFalse(environment.blueNode().logs().contains("Keycloak's user cache is disabled"), "the INFO line on BLUE");
    }

    /** Step 3 on GREEN: an access token revoked through the proxy is inactive on BLUE, which applies it as a single-use record (SC-1). */
    @Test
    void accessTokenRevokedOnGreenIsInactiveOnBlue() {
        TestUser user = createUser(environment.greenNode());
        String accessToken = browser(environment.greenNode()).login(user.username(), user.password(), clientSecret).get("access_token").asText();
        awaitNoBacklog();
        assertTrue(browser(environment.blueNode()).active(accessToken, clientSecret), "the token on BLUE before the revocation");

        new Browser(environment.publicUrl(), environment.publicUrl()).revokeAccessToken(accessToken, clientSecret);
        awaitNoBacklog();
        assertFalse(browser(environment.greenNode()).active(accessToken, clientSecret), "the token on GREEN");
        assertFalse(browser(environment.blueNode()).active(accessToken, clientSecret), "the token on BLUE");
    }

    /**
     * Step 4 on GREEN with a refresh: the used recovery code and a change made directly in GREEN's database, which no event and
     * no invalidation names, reach BLUE with the refresh (R-SPI-42).
     */
    @Test
    void refreshOnGreenCarriesUserChangesWithoutEventsToBlue() {
        KeycloakNode green = environment.greenNode();
        KeycloakNode blue = environment.blueNode();
        List<String> codes = List.of("STATELESS1AAAA", "STATELESS2BBBB", "STATELESS3CCCC");
        TestUser user = createUser(green, SharedEnvironment.recoveryCodes(codes));
        String refreshToken = browser(green).recoveryCode(codes.get(0)).login(user.username(), user.password(), clientSecret)
                .get("refresh_token").asText();
        awaitNoBacklog();

        environment.queryGreenDatabase("UPDATE user_entity SET first_name = 'Direct' WHERE id = '" + user.id() + "'");
        assertEquals("Direct", green.admin().get(REALM_PATH + "/users/" + user.id()).get("firstName").asText(), "GREEN reads the database");
        assertEquals("Test", blue.admin().get(REALM_PATH + "/users/" + user.id()).get("firstName").asText(), "BLUE before the refresh");

        browser(green).refresh(refreshToken, clientSecret);
        awaitNoBacklog();
        assertEquals("Direct", blue.admin().get(REALM_PATH + "/users/" + user.id()).get("firstName").asText(), "BLUE after the refresh");
        assertEquals(2, remainingRecoveryCodes(blue, user.id()), "the remaining codes on BLUE");
        assertThrows(IllegalStateException.class,
                () -> browser(blue).recoveryCode(codes.get(0)).login(user.username(), user.password(), clientSecret), "the used code on BLUE");
    }

    /** CompletenessIT steps 1 and 2 without the user cache: only the wrapped user provider carries these writes (R-SPI-46, L-8, L-21). */
    @Test
    void credentialWritesWithoutEventsOnGreenReachBlue() {
        CompletenessIT.labelChangeReaches(environment, environment.greenNode(), environment.blueNode());
        CompletenessIT.usedHotpCodeFailsOn(environment, environment.greenNode(), environment.blueNode());
    }
}
