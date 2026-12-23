// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

@QuarkusTest
@TestProfile(StatusPageSecretTest.Profile.class)
class StatusPageSecretTest {

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("switchyard.status.require-secret", "true");
        }
    }

    @ConfigProperty(name = "quarkus.http.test-port")
    int controllerPort;

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpResponse<String> get(String path, String authorization) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + controllerPort + path));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void withoutTheSecretThePageShowsOnlyTheNameTheLogoAndThatTheProxyRuns() throws Exception {
        for (String authorization : new String[] {null, "Bearer wrong"}) {
            for (String path : new String[] {"/", "/?view=diagnostics", "/?view=diagnostics&refresh=off", "/?view=%3Cscript%3E"}) {
                minimal(get(path, authorization));
            }
        }
        assertEquals(200, get("/switchyard.svg", null).statusCode());
    }

    private static void minimal(HttpResponse<String> response) {
        {
            assertEquals(200, response.statusCode());
            String body = response.body();
            assertTrue(body.contains("<h1>Switchyard</h1>") && body.contains("<img src=\"/switchyard.svg\""), body);
            assertTrue(body.contains("The proxy runs."), body);
            for (String hidden : new String[] {"BLUE", "GREEN", "Mode", "capture", "Pending", "Delivered", "localhost", "<table", "refresh", "Replication", "outbox", "Outbox", "Dead letters", "Direct send", "route", "serves users", "Rollback", "Clone"}) {
                assertFalse(body.contains(hidden), hidden);
            }
            assertFalse(body.contains("Diagnostics") || body.contains("<script"), body);
        }
    }

    @Test
    void withTheSecretThePageShowsInFull() throws Exception {
        String overview = get("/", "Bearer test-secret-at-least-32-bytes-long").body();
        assertTrue(overview.contains("<strong>BLUE</strong>") && overview.contains("<th>Pending batches</th>"), overview);
        assertTrue(overview.contains("BLUE serves users. Switch to GREEN: "), overview);
        String body = get("/?view=diagnostics", "Bearer test-secret-at-least-32-bytes-long").body();
        assertTrue(body.contains("<th>Pending batches</th>") && body.contains("<th>Delivered</th>"), body);
        assertTrue(body.contains("<th>Pending outbox entries</th>") && body.contains("<th>Dead letters</th>") && body.contains("Direct send attempts observed"), body);
    }
}
