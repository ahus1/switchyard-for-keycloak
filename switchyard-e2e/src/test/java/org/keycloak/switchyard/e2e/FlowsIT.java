// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitNoBacklog;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * The flows of the multi-node milestone in the shared environment (R-E2E-6); each task adds the steps it makes pass.
 */
class FlowsIT {

    private static final int RUNS = 20;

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

    /** Step 6: a logout on {@code BLUE} that races a refresh of the same session on {@code GREEN} while draining (R-PRX-24 … R-PRX-27). */
    @Test
    @Disabled("Fails until the race guard of T-45 orders GREEN's stale snapshot before the logout (R-SPI-28)")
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
