// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitNoBacklog;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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
        CompletableFuture<String> lock = holdInDatabase(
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

    /** Runs a statement on GREEN's database in a transaction that stays open for the given seconds; returns once it is open. */
    private static CompletableFuture<String> holdInDatabase(String statement, String seconds) {
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        CompletableFuture<String> done = CompletableFuture.supplyAsync(
                () -> environment.queryGreenDatabase("BEGIN; " + statement + "; SELECT pg_sleep(" + seconds + "); COMMIT;"), executor);
        done.whenComplete((result, error) -> executor.shutdown());
        Await.until(Duration.ofSeconds(30), "the open transaction", () -> !environment.queryGreenDatabase(
                "SELECT pid FROM pg_stat_activity WHERE query LIKE '%pg_sleep(" + seconds + ")%' AND state = 'active' AND pid <> pg_backend_pid()").isBlank());
        return done;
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
