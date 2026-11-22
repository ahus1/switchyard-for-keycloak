// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;

@QuarkusTest
@TestProfile(StatusPageTest.Profile.class)
class StatusPageTest {

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("switchyard.clusters.blue.url", "http://localhost:18081/?a=1&b='x'");
        }
    }

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    @ConfigProperty(name = "quarkus.application.version")
    String proxyVersion;

    @Inject
    StateStore modes;

    @Inject
    ClusterVersions versions;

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
        assertTrue(body.contains("http://localhost:18082"));
        assertTrue(body.contains("<th>Ready</th>") && body.contains("<th>Capture state</th>") && body.contains("<th>Pending batches</th>"));
    }

    @Test
    void pageRefreshesAndOffersToPauseAndResume() throws Exception {
        assertTrue(modes.compareAndSet(modes.current().mode(), Mode.BLUE, "test"));
        String body = get("/").body();
        assertTrue(body.contains("<meta http-equiv=\"refresh\" content=\"10\">"));
        assertTrue(body.matches("(?s).*Read at \\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\dZ.*"));
        assertTrue(body.contains("<a href=\"/?refresh=off\">"));
        assertTrue(modes.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test"));
        try {
            assertTrue(get("/").body().contains("content=\"2\""));
        } finally {
            assertTrue(modes.compareAndSet(Mode.DRAINING_TO_GREEN, Mode.BLUE, "test"));
        }
        String paused = get("/?refresh=off").body();
        assertFalse(paused.contains("http-equiv"));
        assertTrue(paused.contains("<a href=\"/\">"));
    }

    @Test
    void valuesAreEscaped() throws Exception {
        String body = get("/").body();
        assertTrue(body.contains("http://localhost:18081/?a=1&amp;b=&#39;x&#39;"));
        assertFalse(body.contains("a=1&b="));
    }

    @Test
    void headersForbidScriptsAndFraming() throws Exception {
        var headers = get("/").headers();
        assertEquals("default-src 'none'; img-src 'self'; style-src 'unsafe-inline'; frame-ancestors 'none'",
                headers.firstValue("Content-Security-Policy").orElseThrow());
        assertEquals("nosniff", headers.firstValue("X-Content-Type-Options").orElseThrow());
        assertEquals("no-store", headers.firstValue("Cache-Control").orElseThrow());
    }

    @Test
    void pageShowsTheCachedLogoAndLinksToTheProject() throws Exception {
        String body = get("/").body();
        assertTrue(body.contains("<a class=\"logo\" href=\"https://github.com/ahus1/switchyard\"><img src=\"/switchyard.svg\""), body);
        assertTrue(body.contains(">Switchyard on GitHub</a>"), body);
        var logo = get("/switchyard.svg");
        assertEquals(200, logo.statusCode());
        assertEquals("image/svg+xml", logo.headers().firstValue("Content-Type").orElseThrow());
        assertEquals("public, max-age=86400", logo.headers().firstValue("Cache-Control").orElseThrow());
        assertTrue(logo.body().contains("<svg"));
    }

    @Test
    void pageGivesAVerdictPerClusterAndOverall() throws Exception {
        assertTrue(modes.compareAndSet(modes.current().mode(), Mode.BLUE, "test"));
        String body = get("/").body();
        assertTrue(body.contains("<th>Verdict</th>"), body);
        assertTrue(body.contains("<td><strong class=\"Problem\">Problem</strong>: not ready; the status JSON and the proxy&#39;s log name the cause</td>"),
                "BLUE serves and does not answer: " + body);
        assertTrue(body.contains("<p>Overall: <strong class=\"Problem\">Problem</strong></p>"), body);
    }

    @Test
    void pageNamesAnExtensionFromAnotherRelease() throws Exception {
        try {
            versions.record(ClusterName.BLUE, Map.of("Switchyard-Version", "0.0.1")::get);
            String body = get("/").body();
            assertTrue(body.contains("<td><strong class=\"Problem\">Problem</strong>: its extension and the proxy come from different Switchyard releases;"
                    + " the status JSON names both</td>"), body);
            assertFalse(body.toLowerCase().contains("0.0.1"), "the page names no release");
        } finally {
            versions.record(ClusterName.BLUE, Map.of("Switchyard-Version", proxyVersion)::get);
        }
    }

    @Test
    void pageHasNoVersionErrorOrControls() throws Exception {
        String body = get("/").body().toLowerCase();
        for (String forbidden : new String[] {"<script", "<form", "<button", "<input", "version", "error"}) {
            assertFalse(body.contains(forbidden), forbidden);
        }
    }

    @Test
    void authenticatedEndpointsStillNeedTheSecret() throws Exception {
        assertEquals(401, get("/q/switchyard/status").statusCode());
    }
}
