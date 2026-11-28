// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.freeze;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.junit.QuarkusTest;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

/** The reload without the option of the rules file (D-202); the default test configuration sets none. */
@QuarkusTest
class RulesReloadNotSetTest {

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    @Test
    void answers409WithItsOwnCode() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/rules/reload"))
                .header("Authorization", "Bearer test-secret-at-least-32-bytes-long").POST(HttpRequest.BodyPublishers.noBody()).build();
        HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(409, response.statusCode(), response.body());
        assertEquals("RULES_FILE_NOT_SET", new ObjectMapper().readTree(response.body()).path("code").asText());
    }
}
