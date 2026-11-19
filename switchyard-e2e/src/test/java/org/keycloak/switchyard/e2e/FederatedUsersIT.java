// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;

import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * The scenario of Milestone 2e (D-119): users without import and writes without events reach the other cluster.
 * <p>
 * It runs in the shared environment with its own users and the users of the test federation (D-118), and leaves the
 * proxy in mode {@code BLUE}.
 */
class FederatedUsersIT {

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
     * R-SPI-24, D-112: a login sends no user item for a user without local data; a write to federated storage sends a
     * {@code FEDERATED_USER_UPSERT}, which GREEN rejects until it applies them (T-83).
     */
    @Test
    void userWithoutImportGetsAnItemOnlyOnceFederatedStorageHoldsData() {
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        String username = SwitchyardEnvironment.TEST_FEDERATION_USERS.get(1);
        String userId = "f:" + SwitchyardEnvironment.TEST_FEDERATION_ID + ":" + username;
        String rejected = "FEDERATED_USER_UPSERT of " + userId + " is not applied yet";
        JsonNode tokens = new Browser(environment.publicUrl(), blue.baseUrl())
                .login(username, environment.secrets().userPassword(), environment.secrets().clientSecret());
        String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
        Await.until(SharedEnvironment.TIMEOUT, "the session on GREEN",
                () -> green.admin().get(REALM_PATH + "/users/" + userId + "/sessions").findValuesAsText("id").contains(sid));
        assertFalse(green.logs().contains(rejected), "no user item for the login");

        int status = blue.admin().send("PUT", REALM_PATH + "/switchyard-test/users/" + userId + "/attributes/firstName", "Fiona").statusCode();
        assertEquals(204, status, "the test extension's write");

        Await.until(SharedEnvironment.TIMEOUT, "the FEDERATED_USER_UPSERT on GREEN", () -> green.logs().contains(rejected));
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
}
