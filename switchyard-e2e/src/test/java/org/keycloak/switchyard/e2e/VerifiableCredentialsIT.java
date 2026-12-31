// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.apply;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;

import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.UserUpsert;
import org.keycloak.switchyard.common.VerifiableCredentialSnapshot;

/**
 * Verifiable credentials of stored users and users without import reach the other cluster, with both clusters on the latest Keycloak
 * version with the {@code oid4vc-vci} feature (step 7, first half, D-119).
 * <p>
 * Only the Maven profile {@code extended} runs it (D-50).
 */
class VerifiableCredentialsIT {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SCOPE_ID = "7d4c1e9a-3b2f-4a6d-8e5c-1f0b9a2d3c47";
    private static final String SCOPE_NAME = "switchyard-vc";

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(() -> environment == null ? "no environment" : environment.diagnostics());

    @BeforeAll
    static void start() {
        environment = SwitchyardEnvironment.startWithProxyOnLatestVersion("--features=oid4vc-vci");
        KeycloakNode blue = environment.blueNode();
        // the clone carries both to GREEN
        blue.admin().put(REALM_PATH, Map.of("verifiableCredentialsEnabled", true));
        HttpResponse<String> scope = blue.admin().send("POST", REALM_PATH + "/client-scopes",
                json(Map.of("id", SCOPE_ID, "name", SCOPE_NAME, "protocol", "oid4vc")));
        assertEquals(201, scope.statusCode(), scope.body());
        environment.cloneBlueDatabase();
        environment.startGreen();
        awaitDelivered();
    }

    @AfterAll
    static void stop() {
        if (environment != null) {
            environment.close();
        }
    }

    /**
     * R-SPI-68, R-APL-26: an administrator's verifiable credential and an issued credential on BLUE reach GREEN with their IDs, and an
     * issued credential added on GREEN reaches BLUE, for a stored user and a user without import.
     */
    @Test
    void credentialsReachTheOtherClusterBothWays() {
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        for (String userId : List.of(storedUser(), federatedUser(0))) {
            Tables tables = Tables.of(userId);
            String credentialId = addCredential(blue, userId);
            String issuedOnBlue = addIssued(blue, userId, credentialId, System.currentTimeMillis() + 3_600_000);
            awaitDelivered();
            assertEquals(credentialId + "|" + SCOPE_ID, environment.queryGreenDatabase(
                    "select id, client_scope_id from " + tables.credentials + " where user_id = '" + userId + "'").strip(), "on GREEN");
            assertEquals(issuedOnBlue, issued(environment::queryGreenDatabase, tables, userId), "on GREEN");

            String issuedOnGreen = addIssued(green, userId, credentialId, System.currentTimeMillis() + 3_600_000);
            awaitDelivered();
            assertEquals(sorted(issuedOnBlue, issuedOnGreen), issued(environment::queryBlueDatabase, tables, userId), "on BLUE");
        }
    }

    /** R-SPI-69: an administrator's removals of a verifiable credential and of an issued credential on BLUE reach GREEN. */
    @Test
    void removalsByAnAdministratorReachGreen() {
        KeycloakNode blue = environment.blueNode();
        for (String userId : List.of(storedUser(), federatedUser(1))) {
            Tables tables = Tables.of(userId);
            String credentialId = addCredential(blue, userId);
            String first = addIssued(blue, userId, credentialId, null);
            String second = addIssued(blue, userId, credentialId, null);
            awaitDelivered();
            assertEquals(sorted(first, second), issued(environment::queryGreenDatabase, tables, userId), "on GREEN");

            String vc = REALM_PATH + "/users/" + userId + "/vc";
            assertEquals(204, blue.admin().send("DELETE", vc + "/issued-credentials/" + first, "").statusCode());
            awaitDelivered();
            assertEquals(second, issued(environment::queryGreenDatabase, tables, userId), "the issued credential is gone on GREEN");

            assertEquals(204, blue.admin().send("DELETE", vc + "/credentials/" + SCOPE_NAME, "").statusCode());
            awaitDelivered();
            assertEquals("", environment.queryGreenDatabase("select id from " + tables.credentials + " where user_id = '" + userId + "'").strip(),
                    "the verifiable credential is gone on GREEN");
            assertEquals("", issued(environment::queryGreenDatabase, tables, userId), "with its issued credentials");
        }
    }

    /** R-SPI-70, D-113: a removal by issued credential ID alone, which names no user, on GREEN reaches BLUE. */
    @Test
    void removalByIssuedCredentialIdReachesBlue() {
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        for (String userId : List.of(storedUser(), federatedUser(2))) {
            Tables tables = Tables.of(userId);
            String credentialId = addCredential(blue, userId);
            String issued = addIssued(blue, userId, credentialId, null);
            awaitDelivered();
            assertEquals(issued, issued(environment::queryGreenDatabase, tables, userId), "on GREEN");

            assertEquals(204, green.admin().send("DELETE", REALM_PATH + "/switchyard-test/issued-verifiable-credentials/" + issued, "").statusCode());
            awaitDelivered();
            assertEquals("", issued(environment::queryBlueDatabase, tables, userId), "the issued credential is gone on BLUE");
        }
    }

    /** R-APL-26: an issued credential that has expired is not added on the target, which would remove it at its next expiry task anyway. */
    @Test
    void expiredIssuedCredentialIsNotAdded() {
        KeycloakNode blue = environment.blueNode();
        String userId = storedUser();
        Tables tables = Tables.of(userId);
        String credentialId = addCredential(blue, userId);
        String valid = addIssued(blue, userId, credentialId, System.currentTimeMillis() + 3_600_000);
        String expired = addIssued(blue, userId, credentialId, System.currentTimeMillis() - 1_000);
        awaitDelivered();
        assertEquals(sorted(valid, expired), issued(environment::queryBlueDatabase, tables, userId), "both on BLUE");
        assertEquals(valid, issued(environment::queryGreenDatabase, tables, userId), "only the valid one on GREEN");
    }

    /** R-APL-26, R-APL-7: a verifiable credential for a client scope that the target does not have refuses the batch for a retry. */
    @Test
    void credentialForAMissingClientScopeIsRefusedForARetry() {
        KeycloakNode green = environment.greenNode();
        String userId = storedUser();
        String missing = UUID.randomUUID().toString();
        UserUpsert upsert = new UserUpsert(userId, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, List.of(new VerifiableCredentialSnapshot(UUID.randomUUID().toString(), missing, "r1", 1L, 1L, Map.of())), List.of());
        HttpResponse<String> response = apply(green, environment.secrets().switchyardSecret(), Sealing.batch(environment.secrets().encryptionKey(),
                SharedEnvironment.epoch(green, environment.secrets().switchyardSecret()), ClusterName.BLUE,
                "26.8.2", List.of(userId), List.of(), null, List.of(upsert), null));
        assertEquals(409, response.statusCode(), response.body());
        assertTrue(response.body().contains("\"error\":\"missing_reference\"") && response.body().contains("\"kind\":\"client_scope\"")
                && response.body().contains("\"name\":\"" + missing + "\""), response.body());
    }

    private record Tables(String credentials, String issued) {

        static Tables of(String userId) {
            return userId.startsWith("f:") ? new Tables("fed_user_ver_credential", "fed_issued_ver_credential")
                    : new Tables("user_ver_credential", "issued_ver_credential");
        }
    }

    private static String storedUser() {
        String userId = createUser(environment.blueNode()).id();
        Await.until(SharedEnvironment.TIMEOUT, "the user on GREEN",
                () -> environment.greenNode().admin().send("GET", REALM_PATH + "/users/" + userId, "").statusCode() == 200);
        return userId;
    }

    private static String federatedUser(int index) {
        return "f:" + SwitchyardEnvironment.TEST_FEDERATION_ID + ":" + SwitchyardEnvironment.TEST_FEDERATION_USERS.get(index);
    }

    /** Adds the user's verifiable credential for the scope through the feature's admin endpoint; returns its ID. */
    private static String addCredential(KeycloakNode node, String userId) {
        HttpResponse<String> response = node.admin().send("POST", REALM_PATH + "/users/" + userId + "/vc/credentials",
                json(Map.of("credentialScopeName", SCOPE_NAME)));
        assertEquals(200, response.statusCode(), response.body());
        return environment.queryBlueDatabase("select id from " + Tables.of(userId).credentials + " where user_id = '" + userId + "'").strip();
    }

    /** Adds an issued credential through the test extension, as the feature issues one only to a wallet; returns its ID. */
    private static String addIssued(KeycloakNode node, String userId, String credentialId, Long expiresAt) {
        Map<String, Object> body = new java.util.HashMap<>(Map.of("verifiableCredentialId", credentialId, "clientId", SwitchyardEnvironment.CLIENT_ID));
        if (expiresAt != null) {
            body.put("expiresAt", expiresAt);
        }
        HttpResponse<String> response = node.admin().send("POST", REALM_PATH + "/switchyard-test/users/" + userId + "/issued-verifiable-credentials",
                json(body));
        assertEquals(200, response.statusCode(), response.body());
        try {
            return JSON.readTree(response.body()).get("id").asText();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String issued(UnaryOperator<String> database, Tables tables, String userId) {
        return database.apply("select id from " + tables.issued + " where user_id = '" + userId + "' order by id").strip();
    }

    private static String sorted(String... ids) {
        return String.join("\n", List.of(ids).stream().sorted().toList());
    }

    private static void awaitDelivered() {
        SharedEnvironment.awaitDelivered(environment);
    }

    private static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
