// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.proxy.common.ClusterVersions;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.ingestion.NodeReports;
import org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.state.StateStore;

@QuarkusTest
@TestProfile(StatusPageTest.Profile.class)
class StatusPageTest {

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("switchyard.clusters.blue.url", "http://localhost:18081/?a=1&b='x'", "switchyard.queue.spill-directory", "target/status-page-spill");
        }
    }

    @ConfigProperty(name = "quarkus.http.test-port")
    int controllerPort;

    @ConfigProperty(name = "quarkus.application.version")
    String proxyVersion;

    @Inject
    StateStore modes;

    @Inject
    ClusterVersions versions;

    @Inject
    NodeReports nodeReports;

    @Inject
    Preflight preflight;

    @Inject
    SwitchyardEventStore store;

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpResponse<String> get(String path) throws Exception {
        return get(path, null);
    }

    private HttpResponse<String> get(String path, String authorization) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + controllerPort + path));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static final String SECRET = "Bearer test-secret-at-least-32-bytes-long";

    private long queue(String realm, String user, String session) {
        return store.store(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4",
                "0123456789abcdef", realm, 1L, List.of(user), List.of(session), null,
                List.of(SwitchyardItem.of(new SessionLogout(session, user), TestBodies.NONCE, TestBodies.BODY, null, null)), null, null, null));
    }

    private static String row(String body, String table, String cluster) {
        int from = body.indexOf(table);
        int start = body.indexOf("<tr><td>" + cluster + "</td>", from);
        return body.substring(start, body.indexOf("</tr>", start));
    }

    @Test
    void pageNeedsNoSecretAndShowsTheFields() throws Exception {
        var response = get("/");
        assertEquals(200, response.statusCode());
        assertEquals("text/html; charset=utf-8", response.headers().firstValue("Content-Type").orElseThrow());
        String body = response.body();
        assertTrue(body.contains("<title>Switchyard</title>"));
        assertTrue(body.contains("<meta name=\"color-scheme\" content=\"light dark\">") && body.contains("@media (prefers-color-scheme:dark)"), body);
        assertTrue(body.contains("<strong>BLUE</strong>"));
        assertTrue(body.contains("Desired capture state"));
        assertFalse(body.contains("http://localhost:18082") || body.contains("<pre>") || body.contains("<th>Delivered</th>"), "the overview keeps the URLs, commands and counters to the diagnostics");
        assertTrue(body.contains("<th>Ready</th>") && body.contains("<th>Capture state</th>") && body.contains("<th>Pending batches</th>") && body.contains("<th>Outbox</th>"));
        assertTrue(body.contains("Next step") && body.contains("Problems and attention") && body.contains("<h3>Migration status</h3>"), body);
        String diagnostics = get("/?view=diagnostics").body();
        assertTrue(diagnostics.contains("http://localhost:18082") && diagnostics.contains("<pre>curl") && diagnostics.contains("<th>Delivered</th>"), diagnostics);
    }

    @Test
    void theViewIsSelectedByTheServerAndKeptByTheLinksAndRefresh() throws Exception {
        String overview = get("/").body();
        assertTrue(overview.contains("<a href=\"/\" aria-current=\"page\">Overview</a><a href=\"/?view=diagnostics\">Diagnostics</a>"), overview);
        assertTrue(overview.contains("http-equiv=\"refresh\""));
        String diagnostics = get("/?view=diagnostics").body();
        assertTrue(diagnostics.contains("<a href=\"/?view=diagnostics\" aria-current=\"page\">Diagnostics</a>") && diagnostics.contains("<a href=\"/?view=diagnostics&amp;refresh=off\">"), diagnostics);
        assertTrue(diagnostics.contains("http-equiv=\"refresh\""), "the refresh reloads the same address, so the view stays");
        String paused = get("/?view=diagnostics&refresh=off").body();
        assertFalse(paused.contains("http-equiv"));
        assertTrue(paused.contains("<a href=\"/?refresh=off\">Overview</a>") && paused.contains("<a href=\"/?view=diagnostics\">Turn refresh on</a>"), paused);
        String invalid = get("/?view=%3Cscript%3Ex&refresh=off").body();
        assertTrue(invalid.contains("aria-current=\"page\">Overview</a>") && !invalid.contains("<h2>Controller and proxies</h2>"), invalid);
        assertFalse(invalid.contains("<script") || invalid.contains("script%3E") || invalid.contains("&lt;script"), invalid);
    }

    private void nodeReport(String node) {
        nodeReports.put(new NodeReport(ClusterName.BLUE, node, CaptureState.RECORDING, 3_600_000L, "page-kc", new NodeReport.View("v1", List.of("secret-host-a", "secret-host-b")),
                List.of(), new NodeReport.Facts(proxyVersion, "26.6.4", "key", 300L, Map.of(), List.of()), 1));
    }

    @Test
    void pageCountsRecordingNodesWithoutNamingThemAndTheJsonNamesTheMissing() throws Exception {
        nodeReport("secret-host-a");
        String page = get("/").body();
        assertTrue(row(page, "<th>Nodes</th>", "BLUE").contains("1 of 2 record"), page);
        assertFalse(page.contains("secret-host"), page);
        var json = get("/q/switchyard/status", SECRET).body();
        assertTrue(json.contains("\"cacheClusters\":[{\"name\":\"page-kc\",\"members\":2,\"recording\":1,\"split\":false,\"reporting\":true"), json);
        assertTrue(json.contains("\"notReporting\":[\"secret-host-b\"]"), json);

        nodeReport("secret-host-b");
        assertTrue(row(get("/").body(), "<th>Nodes</th>", "BLUE").contains("2 of 2 record"));
    }

    // R-STA-20
    @Test
    void pageCountsWorkflowsAndRealmsPerClusterWithoutNames() throws Exception {
        var next = "disable the workflow on BLUE for the window";
        preflight.remember(new Preflight.Result(java.time.Instant.now(), List.of(
                new Preflight.Check(StatusCode.WORKFLOW_ACROSS_SWITCH, Preflight.Status.WARN, ClusterName.BLUE,
                        "realm secret-realm-a, workflow secret-wf-1: a step runs after 30d", next, "secret-realm-a"),
                new Preflight.Check(StatusCode.WORKFLOW_ACROSS_SWITCH, Preflight.Status.WARN, ClusterName.BLUE,
                        "realm secret-realm-a, workflow secret-wf-2: a step runs after 30d", next, "secret-realm-a"),
                new Preflight.Check(StatusCode.WORKFLOW_ACROSS_SWITCH, Preflight.Status.WARN, ClusterName.BLUE,
                        "realm secret-realm-b, workflow secret-wf-3: a step runs after 30d", next, "secret-realm-b"),
                new Preflight.Check(StatusCode.WORKFLOW_ACROSS_SWITCH, Preflight.Status.WARN, ClusterName.GREEN,
                        "realm secret-realm-a, workflow secret-wf-4: a step runs after 30d", next, "secret-realm-a"))));
        try {
            String overview = get("/").body();
            assertTrue(overview.contains("2 checks need attention") && !overview.contains("WORKFLOW_ACROSS_SWITCH"), overview);
            String page = get("/?view=diagnostics").body();
            assertTrue(page.contains("WORKFLOW_ACROSS_SWITCH (BLUE): 3 workflows in 2 realms;"), page);
            assertTrue(page.contains("WORKFLOW_ACROSS_SWITCH (GREEN): 1 workflow in 1 realm;"), page);
            assertTrue(page.contains("2 checks need attention"), page);
            assertFalse(page.contains("secret-"), page);
            assertTrue(get("/q/switchyard/status", SECRET).body().contains("secret-wf-3"));
        } finally {
            preflight.remember(null);
        }
    }

    // R-STA-23
    @Test
    void pageShowsPerClusterWhetherItSpillsItsSpilledBatchesAndBytes() throws Exception {
        store.purge(ClusterName.GREEN);
        for (int i = 0; i < 4; i++) {
            store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "page-spill-u" + i), 100, new SwitchyardEventStore.Limits(300, 16L * 1024 * 1024 + 100_000, true), false);
        }
        try {
            // the writer thread writes the spilled batch to disk after the store returns
            await("the spilled batch on the disk").pollInterval(Duration.ofMillis(2)).until(() -> store.stats(ClusterName.GREEN).diskBytes() != 0);
            // R-STA-23: the status reports the spill per target, and a spilled batch counts as pending
            var targets = new com.fasterxml.jackson.databind.ObjectMapper().readTree(get("/q/switchyard/status", SECRET).body()).get("targets");
            var spill = targets.get("GREEN").get("spill");
            assertTrue(spill.get("enabled").asBoolean(), spill.toString());
            assertTrue(spill.get("spilling").asBoolean(), spill.toString());
            assertEquals(1, spill.get("spilledBatches").asLong());
            assertEquals(100, spill.get("spilledBytes").asLong());
            assertTrue(spill.get("diskBytes").asLong() > 0, spill.toString());
            assertEquals(300, spill.get("memoryBytes").asLong());
            assertFalse(spill.has("behindSpill"));
            assertFalse(spill.has("fault"), spill.toString());
            assertEquals(4, targets.get("GREEN").get("pending").asLong(), "a spilled batch counts as pending");
            assertFalse(targets.get("BLUE").get("spill").get("spilling").asBoolean());
            assertEquals(0, targets.get("BLUE").get("spill").get("spilledBatches").asLong());
            String page = get("/?view=diagnostics").body();
            assertTrue(page.contains("<th>Spills</th><th>Spilled batches</th><th>Spilled bytes</th><th>Bytes on disk</th>"), page);
            assertTrue(row(page, "<th>Spills</th>", "GREEN").matches("<tr><td>GREEN</td><td>yes</td><td>1</td><td>100</td><td>\\d+</td><td>none</td>"), row(page, "<th>Spills</th>", "GREEN"));
            assertEquals("<tr><td>BLUE</td><td>no</td><td>0</td><td>0</td><td>0</td><td>none</td>", row(page, "<th>Spills</th>", "BLUE"));
            assertFalse(page.contains("its spill cannot be read"), page);
            assertFalse(page.contains("The spill is off"), page);
        } finally {
            store.purge(ClusterName.GREEN);
        }
        assertTrue(row(get("/?view=diagnostics").body(), "<th>Spills</th>", "GREEN").startsWith("<tr><td>GREEN</td><td>no</td><td>0</td>"));
    }

    @Test
    void pageShowsTheAdviceWithTheCommand() throws Exception {
        String overview = get("/").body();
        assertTrue(overview.contains("Wake Switchyard before an upgrade.") && !overview.contains("curl"), overview);
        String body = get("/?view=diagnostics").body();
        assertTrue(body.contains("<h2>Advice</h2>"), body);
        assertTrue(body.contains("Wake Switchyard before an upgrade."), body);
        assertTrue(body.contains("<pre>curl -sS --fail-with-body -X POST -H &quot;Authorization: Bearer $SWITCHYARD_SECRET&quot;"), body);
        assertFalse(body.contains("test-secret"));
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
        String body = get("/?view=diagnostics").body();
        assertTrue(body.contains("http://localhost:18081/?a=1&amp;b=&#39;x&#39;"));
        assertFalse(body.contains("a=1&b="));
    }

    @Test
    void headersForbidScriptsAndFraming() throws Exception {
        for (String path : new String[] {"/", "/?view=diagnostics", "/?view=other"}) {
            var headers = get(path).headers();
            assertEquals("default-src 'none'; img-src 'self'; style-src 'unsafe-inline'; frame-ancestors 'none'",
                    headers.firstValue("Content-Security-Policy").orElseThrow());
            assertEquals("nosniff", headers.firstValue("X-Content-Type-Options").orElseThrow());
            assertEquals("no-store", headers.firstValue("Cache-Control").orElseThrow());
        }
    }

    @Test
    void pageShowsTheCachedLogoAndLinksToTheProject() throws Exception {
        String body = get("/").body();
        assertTrue(body.contains("<a class=\"logo\" href=\"https://github.com/ahus1/switchyard-for-keycloak\"><img src=\"/switchyard-compact.svg\" alt=\"Switchyard for Keycloak\" width=\"240\" height=\"67\">"), body);
        assertTrue(body.contains(">Switchyard on GitHub</a>"), body);
        var logo = get("/switchyard.svg");
        assertEquals(200, logo.statusCode());
        assertEquals("image/svg+xml", logo.headers().firstValue("Content-Type").orElseThrow());
        assertEquals("public, max-age=86400, immutable", logo.headers().firstValue("Cache-Control").orElseThrow());
        assertTrue(logo.body().contains("<svg"));

        var compact = get("/switchyard-compact.svg");
        assertEquals(200, compact.statusCode());
        assertEquals("image/svg+xml", compact.headers().firstValue("Content-Type").orElseThrow());
        assertEquals("public, max-age=86400, immutable", compact.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals(java.nio.file.Files.readString(java.nio.file.Path.of("..", "docs", "logo", "switchyard-compact.svg")), compact.body());
        assertFalse(compact.body().equals(logo.body()), "the compact logo has its own path, so a cached legacy logo is not reused");
        assertTrue(get("/?view=diagnostics").body().contains("<img src=\"/switchyard-compact.svg\" alt=\"Switchyard for Keycloak\" width=\"240\" height=\"67\">"));
    }

    @Test
    void pageHasACachedFavicon() throws Exception {
        assertTrue(get("/").body().contains("<link rel=\"icon\" type=\"image/svg+xml\" href=\"/favicon.svg\">"));
        var icon = get("/favicon.svg");
        assertEquals(200, icon.statusCode());
        assertEquals("image/svg+xml", icon.headers().firstValue("Content-Type").orElseThrow());
        assertEquals("public, max-age=86400, immutable", icon.headers().firstValue("Cache-Control").orElseThrow());
        assertTrue(icon.body().contains("<svg"));
    }

    @Test
    void pageGivesAVerdictPerClusterAndOverall() throws Exception {
        assertTrue(modes.compareAndSet(modes.current().mode(), Mode.BLUE, "test"));
        String body = get("/").body();
        assertTrue(body.contains("<th>Verdict</th>"), body);
        assertTrue(body.contains("<td><strong class=\"Problem\">Problem</strong>: not ready; the status JSON and the controller&#39;s log name the cause</td>"),
                "BLUE serves and does not answer: " + body);
        assertTrue(body.contains("<h3>Migration status</h3><p><strong class=\"Problem\">Problem</strong></p>"), body);
    }

    private void greenNode(String node, CaptureRoute route, boolean configured, Boolean reachable) {
        var report = new NodeReport(ClusterName.GREEN, node, CaptureState.SLEEPING, route, configured, reachable, null, 3_600_000L, null, null, List.of(),
                new NodeReport.Facts(proxyVersion, "26.6.4", "key", 300L, Map.of(), List.of()), 1);
        nodeReports.put(report);
    }

    // R-STA-30, R-STA-31, R-STA-32
    @Test
    void pageShowsTheRoutePeersAndOutboxesWithoutNodesOrUrlsAndWithOrWithoutTheSecret() throws Exception {
        greenNode("secret-green-a", CaptureRoute.DIRECT, true, true);
        greenNode("secret-green-b", CaptureRoute.PROXY, false, null);
        for (String authorization : new String[] {null, SECRET}) {
            String body = get("/?view=diagnostics", authorization).body();
            assertTrue(body.contains("Chosen route: <strong>proxy</strong>"), body);
            String route = row(body, "<th>Route of its nodes</th>", "GREEN");
            assertTrue(route.contains("<td>mixed: 1 direct, 1 proxy</td><td>mixed: 1 yes, 1 not configured</td>"), route);
            assertTrue(route.contains("<td>unavailable</td><td>unavailable</td><td>unavailable</td>"), "GREEN has not reported counts: " + route);
            assertFalse(body.contains("Direct send attempts"), body);
            for (String forbidden : new String[] {"secret-green", "26.6.4"}) {
                assertFalse(body.contains(forbidden), forbidden);
            }
        }
    }

    // R-STA-8, R-STA-15: the page and the JSON give each cluster one verdict
    @Test
    void thePageVerdictOfEachClusterIsTheStatusJsonVerdict() throws Exception {
        String body = get("/").body();
        var json = get("/q/switchyard/status", SECRET).body();
        for (String cluster : new String[] {"BLUE", "GREEN"}) {
            String verdict = row(body, "<th>Verdict</th>", cluster);
            String level = verdict.replaceAll("(?s).*<strong class=\"(\\w+)\">.*", "$1").toUpperCase(Locale.ROOT);
            int at = json.indexOf("\"" + cluster + "\":{");
            assertTrue(json.indexOf("\"verdict\":\"" + level + "\"", at) > at, cluster + " " + level + " " + verdict);
        }
    }

    @Test
    void pageNamesAnExtensionFromAnotherRelease() throws Exception {
        try {
            versions.record(ClusterName.BLUE, Map.of("Switchyard-Version", "0.0.1")::get);
            String body = get("/").body();
            assertTrue(body.contains("<td><strong class=\"Problem\">Problem</strong>: its extension and the proxy come from different Switchyard releases;"
                    + " the status JSON names both</td>"), body);
            assertFalse(body.toLowerCase(Locale.ROOT).contains("0.0.1"), "the page names no release");
        } finally {
            versions.record(ClusterName.BLUE, Map.of("Switchyard-Version", proxyVersion)::get);
        }
    }

    @Test
    void pageHasNoVersionErrorOrControls() throws Exception {
        for (String path : new String[] {"/", "/?view=diagnostics"}) {
            String body = get(path).body().toLowerCase(Locale.ROOT).replace(" names and versions are in the authenticated status json.", "");
            for (String forbidden : new String[] {"<script", "<form", "<button", "<input", "<details", "version", "error"}) {
                assertFalse(body.contains(forbidden), path + " " + forbidden);
            }
        }
    }

    @Test
    void pageShowsTheCountersPerClusterWithoutIdsReasonsOrVersions() throws Exception {
        long failed = queue("secret-realm-x", "secret-user-x", "secret-session-x");
        assertTrue(store.claim(ClusterName.GREEN, failed).isPresent());
        store.complete(failed, DeliveryOutcome.FAILED, "boom-reason-x");
        long delivered = queue("secret-realm-x", "secret-user-y", "secret-session-y");
        assertTrue(store.claim(ClusterName.GREEN, delivered).isPresent());
        store.complete(delivered, DeliveryOutcome.APPLIED, null);
        queue("secret-realm-x", "secret-user-z", "secret-session-z");
        long retried = queue("secret-realm-x", "secret-user-w", "secret-session-w");
        assertTrue(store.claim(ClusterName.GREEN, retried).isPresent());
        store.release(retried, Duration.ofHours(1), "retry-reason-x");
        try {
            String body = get("/?view=diagnostics").body();
            String counters = "<th>Delivered</th>";
            assertTrue(body.contains(counters), body);
            for (String header : new String[] {"Pending batches", "In flight", "Failed", "Rejected", "Held requests", "Hold timeouts",
                    "Oldest pending batch, accepted"}) {
                assertTrue(body.contains("<th>" + header + "</th>"), header);
            }
            assertTrue(row(body, counters, "GREEN").matches("(?s)<tr><td>GREEN</td><td>\\d+</td><td>\\d+</td><td>0</td><td>1</td><td>0</td><td>\\d+ s</td>"),
                    row(body, counters, "GREEN"));
            assertTrue(row(body, "<th>Held requests</th>", "GREEN").matches("(?s)<tr><td>GREEN</td><td>(?:0|unavailable)</td><td>(?:0|unavailable)</td>"));
            assertTrue(row(body, counters, "BLUE").endsWith("<td>none</td>"), row(body, counters, "BLUE"));
            assertTrue(body.contains("<code>/q/switchyard/status</code>"), body);
            for (String forbidden : new String[] {"secret-realm", "secret-user", "secret-session", "boom-reason", "retry-reason", "26.6.4",
                    "0123456789abcdef", "seqId"}) {
                assertFalse(body.contains(forbidden), forbidden);
            }
        } finally {
            store.purge(ClusterName.GREEN);
        }
    }

    @Test
    void pageShowsInFullWithOrWithoutTheSecretWhileTheOptionIsOff() throws Exception {
        for (String authorization : new String[] {null, "Bearer wrong", SECRET}) {
            String body = get("/?view=diagnostics", authorization).body();
            assertTrue(body.contains("<th>Pending batches</th>") && body.contains("<th>Delivered</th>"), body);
            assertTrue(get("/", authorization).body().contains("<th>Pending batches</th>"));
        }
    }

    @Test
    void authenticatedEndpointsStillNeedTheSecret() throws Exception {
        assertEquals(401, get("/q/switchyard/status").statusCode());
    }
}
