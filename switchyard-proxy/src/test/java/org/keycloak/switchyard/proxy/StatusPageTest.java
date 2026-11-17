// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

@QuarkusTest
@TestProfile(StatusPageTest.Profile.class)
class StatusPageTest {

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("switchyard.clusters.blue.url", "http://localhost:18081/?a=1&b=<i>x</i>");
        }
    }

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + path)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void pageNeedsNoSecretAndShowsTheFields() throws Exception {
        var response = get("/");
        assertEquals(200, response.statusCode());
        assertEquals("text/html; charset=utf-8", response.headers().firstValue("Content-Type").orElseThrow());
        String body = response.body();
        assertTrue(body.contains("<title>Switchyard</title>"));
        assertTrue(body.contains("<strong>BLUE</strong>"));
        assertTrue(body.contains("Desired capture state"));
        assertTrue(body.contains("http://localhost:19082"));
        assertTrue(body.contains("<th>Ready</th>") && body.contains("<th>Capture state</th>") && body.contains("<th>Pending batches</th>"));
    }

    @Test
    void valuesAreEscaped() throws Exception {
        String body = get("/").body();
        assertTrue(body.contains("http://localhost:18081/?a=1&amp;b=&lt;i&gt;x&lt;/i&gt;"));
        assertFalse(body.contains("<i>x</i>"));
    }

    @Test
    void headersForbidScriptsAndFraming() throws Exception {
        var headers = get("/").headers();
        assertEquals("default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'",
                headers.firstValue("Content-Security-Policy").orElseThrow());
        assertEquals("nosniff", headers.firstValue("X-Content-Type-Options").orElseThrow());
    }

    @Test
    void pageHasNoVersionErrorOrControls() throws Exception {
        String body = get("/").body().toLowerCase();
        for (String forbidden : new String[] {"<script", "<form", "<button", "<input", "<a ", "version", "error"}) {
            assertFalse(body.contains(forbidden), forbidden);
        }
    }

    @Test
    void authenticatedEndpointsStillNeedTheSecret() throws Exception {
        assertEquals(401, get("/q/switchyard/status").statusCode());
    }
}
