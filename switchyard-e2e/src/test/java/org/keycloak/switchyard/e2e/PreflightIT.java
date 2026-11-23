// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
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

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.common.DatabaseFacts;
import org.keycloak.switchyard.common.DatabaseFacts.Reason;
import org.keycloak.switchyard.common.DatabaseFacts.WorkflowReason;

/**
 * The extension's preflight endpoint reports the facts that a cluster's database holds (T-146, R-PRE-5, R-PRE-6, R-PRE-8, A-64).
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

    @Test
    void reportsTheWorkflowsThatCouldRunTwiceAndUserManagedAccess() throws IOException {
        KeycloakNode node = environment.blueNode();
        String realm = "preflight-" + UUID.randomUUID().toString().substring(0, 8);
        node.admin().post("", Map.of("realm", realm, "enabled", true, "userManagedAccessAllowed", true));
        try {
            String path = "/" + realm + "/workflows";
            node.admin().post(path, Map.of("name", "delayed", "on", "user-created",
                    "steps", List.of(Map.of("uses", "disable-user", "after", "30d"))));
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
            assertEquals(List.of(new Reason(WorkflowReason.DELAYED_STEP, "30d")), reported.workflows().get(0).reasons());
            assertEquals(List.of(new Reason(WorkflowReason.SCHEDULE, "1d")), reported.workflows().get(1).reasons());
        } finally {
            node.admin().delete("/" + realm);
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
