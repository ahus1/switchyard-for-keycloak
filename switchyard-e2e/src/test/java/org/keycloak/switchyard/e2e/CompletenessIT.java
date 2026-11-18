// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.credential;
import static org.keycloak.switchyard.e2e.SharedEnvironment.otp;
import static org.keycloak.switchyard.e2e.SharedEnvironment.otpCounter;

import java.util.List;
import java.util.Map;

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
