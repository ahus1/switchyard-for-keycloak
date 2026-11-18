// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.credential;
import static org.keycloak.switchyard.e2e.SharedEnvironment.otp;
import static org.keycloak.switchyard.e2e.SharedEnvironment.otpCounter;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * The completeness scenario of Milestone 2d (D-95): credential writes without events reach the other cluster.
 * <p>
 * It runs in the shared environment with its own users and leaves the proxy in mode {@code BLUE}.
 * {@code BLUE} has the user cache, whose invalidations carry these writes too (R-SPI-37), so {@link StatelessIT} repeats
 * steps 1 and 2 on a cluster without it, which only the wrapped user provider covers.
 */
class CompletenessIT {

    static final String OTP_SECRET = "switchyard-hotp-secret";
    static final String REFRESH_SERVICE_CLIENT = "switchyard-service-refresh";
    static final String SERVICE_CLIENT = "switchyard-service";

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    /** Step 1, R-SPI-46, L-8: a changed credential label, which emits no event, shows on GREEN without a login. */
    @Test
    void credentialLabelChangeReachesGreen() {
        labelChangeReaches(environment, environment.blueNode(), environment.greenNode());
    }

    /** Step 2, R-SPI-46, L-21, KF-13: a HOTP code used in a login abandoned at a required action fails on GREEN. */
    @Test
    void hotpCodeUsedInAnAbandonedLoginFailsOnGreen() {
        usedHotpCodeFailsOn(environment, environment.blueNode(), environment.greenNode());
    }

    /** Step 3, R-SPI-51, D-68: a service-account session with a refresh token survives the cutover to GREEN and back. */
    @Test
    void serviceAccountSessionWithARefreshTokenWorksAfterACutover() {
        ProxyNode proxy = environment.proxy();
        String secret = environment.secrets().clientSecret();
        Browser client = new Browser(environment.publicUrl(), environment.publicUrl()).client(REFRESH_SERVICE_CLIENT);
        JsonNode tokens = client.clientCredentials(secret);
        String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
        String userId = Browser.claims(tokens.get("access_token").asText()).get("sub").asText();
        SharedEnvironment.awaitNoBacklog(environment);
        assertNotNull(SharedEnvironment.session(environment.greenNode(), userId, sid), "the session on GREEN");
        try {
            proxy.cutover("DRAINING_TO_GREEN");
            proxy.cutover("GREEN");
            JsonNode onGreen = client.refresh(tokens.get("refresh_token").asText(), secret);
            assertEquals(sid, Browser.claims(onGreen.get("refresh_token").asText()).get("sid").asText());
            proxy.cutover("DRAINING_TO_BLUE");
            proxy.cutover("BLUE");
            JsonNode onBlue = client.refresh(onGreen.get("refresh_token").asText(), secret);
            assertEquals(sid, Browser.claims(onBlue.get("refresh_token").asText()).get("sid").asText());
        } finally {
            String mode = proxy.status().get("mode").asText();
            if (mode.equals("GREEN")) {
                proxy.cutover("DRAINING_TO_BLUE");
            }
            if (!mode.equals("BLUE")) {
                proxy.cutover("BLUE");
            }
        }
    }

    /** Step 4, R-SPI-52: a client without refresh tokens for the grant gets a transient session, which sends nothing. */
    @Test
    void transientServiceAccountSessionSendsNothing() {
        SharedEnvironment.awaitNoBacklog(environment);
        long before = SharedEnvironment.accepted("GREEN");
        JsonNode tokens = new Browser(environment.publicUrl(), environment.blueNode().baseUrl()).client(SERVICE_CLIENT)
                .clientCredentials(environment.secrets().clientSecret());
        assertNull(tokens.get("refresh_token"), "no refresh token");
        SharedEnvironment.awaitNoBacklog(environment);
        assertEquals(before, SharedEnvironment.accepted("GREEN"), "batches GREEN's queue accepted");
    }

    static void labelChangeReaches(SwitchyardEnvironment environment, KeycloakNode source, KeycloakNode target) {
        TestUser user = createUser(source, otp(OTP_SECRET, "totp", "phone"));
        SharedEnvironment.awaitNoBacklog(environment);
        String credentialId = credential(target, user.id(), "otp").get("id").asText();

        source.admin().putText(REALM_PATH + "/users/" + user.id() + "/credentials/" + credentialId + "/userLabel", "tablet");
        SharedEnvironment.awaitNoBacklog(environment);

        assertEquals("tablet", credential(target, user.id(), "otp").get("userLabel").asText(), "the label on " + target.name());
    }

    static void usedHotpCodeFailsOn(SwitchyardEnvironment environment, KeycloakNode source, KeycloakNode target) {
        TestUser user = createUser(source, otp(OTP_SECRET, "hotp", "token"));
        source.admin().put(REALM_PATH + "/users/" + user.id(), Map.of("requiredActions", List.of("UPDATE_PASSWORD")));
        SharedEnvironment.awaitNoBacklog(environment);
        String code = Browser.hotp(OTP_SECRET, 0);

        new Browser(environment.publicUrl(), source.baseUrl()).otpCode(code).loginUntilPasswordUpdate(user.username(), user.password());
        SharedEnvironment.awaitNoBacklog(environment);

        assertEquals(1, otpCounter(target, user.id()), "the counter on " + target.name());
        IllegalStateException rejected = assertThrows(IllegalStateException.class,
                () -> new Browser(environment.publicUrl(), target.baseUrl()).otpCode(code).loginUntilPasswordUpdate(user.username(), user.password()));
        assertEquals("Keycloak rejected the OTP code", rejected.getMessage());
    }
}
