// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DatabaseFacts;
import org.keycloak.switchyard.common.DatabaseFacts.Reason;
import org.keycloak.switchyard.common.DatabaseFacts.WorkflowReason;

/**
 * The extension's preflight endpoint reports the facts that a cluster's database holds on both versions (T-146, T-183, R-PRE-5, R-PRE-6, R-PRE-8,
 * R-PRE-10, R-PRE-14, A-64),
 * and the proxy's preflight check refuses a wake while an extension of another Switchyard release runs, and warns of a workflow
 * without blocking the cutover (T-147, scenario steps 1 and 3, R-PRE-1 … R-PRE-4, R-STA-10).
 */
class PreflightIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    @ParameterizedTest
    @EnumSource(ClusterName.class)
    void reportsTheWorkflowsThatCouldRunTwiceUserManagedAccessAndSsfPollReceivers(ClusterName cluster) throws IOException {
        KeycloakNode node = cluster == ClusterName.BLUE ? environment.blueNode() : environment.greenNode();
        String realm = "preflight-" + UUID.randomUUID().toString().substring(0, 8);
        // without SSF enabled, the attributes of a transmitter and its receivers stand in for a real stream (T-173)
        node.admin().post("", Map.of("realm", realm, "enabled", true, "userManagedAccessAllowed", true,
                "attributes", Map.of("ssf.transmitterEnabled", "true")));
        try {
            node.admin().post("/" + realm + "/clients", Map.of("clientId", "poll-receiver", "attributes",
                    Map.of("ssf.enabled", "true", "ssf.stream.delivery.method", "urn:ietf:rfc:8936")));
            node.admin().post("/" + realm + "/clients", Map.of("clientId", "push-receiver", "attributes",
                    Map.of("ssf.enabled", "true", "ssf.stream.delivery.method", "urn:ietf:rfc:8935")));
            node.admin().post("/" + realm + "/clients", Map.of("clientId", "disabled-poll-receiver", "enabled", false, "attributes",
                    Map.of("ssf.enabled", "true", "ssf.stream.delivery.method", "https://schemas.openid.net/secevent/risc/delivery-method/poll")));
            String path = "/" + realm + "/workflows";
            node.admin().post(path, Map.of("name", "delayed", "on", "user-created",
                    "steps", List.of(Map.of("uses", "disable-user"), Map.of("uses", "delete-user", "after", "30d"))));
            node.admin().post(path, Map.of("name", "periodic", "schedule", Map.of("after", "1d"),
                    "steps", List.of(Map.of("uses", "disable-user"))));
            node.admin().post(path, Map.of("name", "immediate", "on", "user-created",
                    "steps", List.of(Map.of("uses", "disable-user"))));

            HttpResponse<String> response = preflight(node, environment.secrets().switchyardSecret());
            assertEquals(200, response.statusCode(), response.body());
            DatabaseFacts facts = MAPPER.readValue(response.body(), DatabaseFacts.class);
            assertEquals("PostgreSQL", facts.databaseVendor());
            DatabaseFacts.Realm reported = facts.realms().stream().filter(r -> r.name().equals(realm)).findFirst().orElseThrow();
            assertTrue(reported.userManagedAccess());
            assertEquals(List.of("delayed", "periodic"), reported.workflows().stream().map(DatabaseFacts.Workflow::name).toList(),
                    "the workflow without a delay or schedule passes");
            assertEquals(List.of(new Reason(WorkflowReason.DELAYED_STEP, "30d", 2, "delete-user")), reported.workflows().get(0).reasons());
            assertEquals(List.of(new Reason(WorkflowReason.SCHEDULE, "1d")), reported.workflows().get(1).reasons());
            assertEquals(List.of("poll-receiver"), reported.ssfPollClients(), "a push stream and a disabled client pass");
        } finally {
            node.admin().delete("/" + realm);
        }
    }

    @Test
    void anExtensionOfAnotherReleaseRefusesAWakeAndShowsAsAnErrorInThePreflight() {
        ProxyNode proxy = environment.proxy();
        assertFalse(hasError(proxy.preflight(), "VERSION_MISMATCH"), "the unmodified environment has no mismatch");
        KeycloakNode other = environment.startBlueNodeWithExtensionVersion("0.0.1");
        try {
            Await.until(Duration.ofMinutes(2), "the preflight reports the other release as an error", () -> hasError(proxy.preflight(), "VERSION_MISMATCH"));
            HttpResponse<String> wake = proxy.captureResponse("RECORDING");
            assertEquals(409, wake.statusCode(), wake.body());
            JsonNode refusal = readTree(wake.body());
            assertEquals("VERSION_MISMATCH", refusal.get("code").asText());
            assertTrue(refusal.get("reason").asText().contains("0.0.1") && refusal.get("reason").asText().contains(proxy.status().get("proxyVersion").asText()),
                    "the refusal names both versions: " + wake.body());
            assertFalse(refusal.get("next").asText().isBlank());
        } finally {
            environment.stopNode(other);
        }
        Await.until(Duration.ofMinutes(3), "the stopped node's report is gone", () -> !hasError(proxy.preflight(), "VERSION_MISMATCH"));
        assertEquals(200, proxy.captureResponse("RECORDING").statusCode());
    }

    @Test
    void aWorkflowThatCouldRunTwiceWarnsNamingRealmAndWorkflowAndTheCutoverProceeds() {
        ProxyNode proxy = environment.proxy();
        KeycloakNode node = environment.blueNode();
        String realm = "preflight-" + UUID.randomUUID().toString().substring(0, 8);
        node.admin().post("", Map.of("realm", realm, "enabled", true));
        try {
            node.admin().post("/" + realm + "/workflows", Map.of("name", "disable-inactive-users", "schedule", Map.of("after", "1d"),
                    "steps", List.of(Map.of("uses", "disable-user", "after", "90d"))));
            proxy.capture("RECORDING");
            JsonNode result = proxy.preflight();
            JsonNode warning = null;
            for (JsonNode check : result.get("checks")) {
                if (check.get("code").asText().equals("WORKFLOW_ACROSS_SWITCH") && check.get("detail").asText().contains(realm)) {
                    warning = check;
                }
            }
            assertTrue(warning != null, "a warning for the workflow: " + result);
            assertEquals("WARN", warning.get("status").asText());
            assertEquals("BLUE", warning.get("cluster").asText());
            assertTrue(warning.get("detail").asText().contains("disable-inactive-users"), warning.toString());
            assertFalse(hasError(result, "VERSION_MISMATCH") || hasError(result, "NODE_NOT_RECORDING"), result.toString());
            assertFalse(has(result, "CUSTOM_PROVIDER", "WARN"),
                    "the shipped providers of the resource SPIs, which the nodes of both versions report (T-183), are no custom providers: " + result);
            assertTrue(proxy.status().has("preflight"), "the status shows the result");

            proxy.cutover("GREEN");
            proxy.cutover("BLUE");
        } finally {
            node.admin().delete("/" + realm);
        }
    }

    private static boolean hasError(JsonNode result, String code) {
        return has(result, code, "ERROR");
    }

    private static boolean has(JsonNode result, String code, String status) {
        for (JsonNode check : result.get("checks")) {
            if (check.get("code").asText().equals(code) && check.get("status").asText().equals(status)) {
                return true;
            }
        }
        return false;
    }

    private static JsonNode readTree(String body) {
        try {
            return MAPPER.readTree(body);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    void refusesAMissingOrWrongSecret() {
        KeycloakNode node = environment.greenNode();
        assertEquals(401, preflight(node, null).statusCode());
        assertEquals(401, preflight(node, "wrong").statusCode());
        assertEquals(200, preflight(node, environment.secrets().switchyardSecret()).statusCode());
    }

    private static HttpResponse<String> preflight(KeycloakNode node, String secret) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(node.baseUrl() + "/realms/master/switchyard/preflight"))
                .timeout(Duration.ofSeconds(30)).GET();
        if (secret != null) {
            request.header("Authorization", "Bearer " + secret);
        }
        try {
            return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
