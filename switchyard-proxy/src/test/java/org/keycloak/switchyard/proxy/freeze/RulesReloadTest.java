// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.freeze;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.proxy.ManagementRoutes;
import org.keycloak.switchyard.proxy.state.StateStore;
import org.keycloak.switchyard.proxy.state.Timeline;

/** The reload of the operator's rules file (R-CFG-13, D-202). */
@QuarkusTest
@TestProfile(RulesReloadTest.Own.class)
class RulesReloadTest {

    private static final Path RULES = Path.of("target", "rules-reload-test-rules.yaml");
    private static final String SECRET = "Bearer test-secret-at-least-32-bytes-long";
    private static final String ALL = "POST,PUT,PATCH,DELETE ";
    private static final String BASE = """
            rules:
              - path: /admin/realms/{realm}/users/{user}/lock
                category: frozen
                message: locked
              - path: /realms/{realm}/custom/{thing}
                category: frozen
                message: custom frozen
              - path: /admin/realms/{realm}/groups/{group}/open-here
                category: open
            """;

    public static class Own implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            write(BASE);
            return Map.of("switchyard.rules-file", RULES.toAbsolutePath().toString());
        }
    }

    private static final List<LogRecord> logged = new CopyOnWriteArrayList<>();
    private static final Handler HANDLER = new Handler() {
        @Override
        public void publish(LogRecord record) {
            logged.add(record);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    @TestHTTPResource
    URL publicUrl;

    @Inject
    StateStore modes;

    @Inject
    RulesFile controllerRules;

    @Inject
    OperatorRules operatorRules;

    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper mapper = new ObjectMapper();

    private static void write(String content) {
        try {
            Files.createDirectories(RULES.getParent());
            Files.writeString(RULES, content);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @BeforeAll
    static void listen() {
        java.util.logging.Logger.getLogger(WriteGate.class.getName()).addHandler(HANDLER);
        java.util.logging.Logger.getLogger(ManagementRoutes.class.getName()).addHandler(HANDLER);
    }

    @AfterAll
    static void stopListening() {
        java.util.logging.Logger.getLogger(WriteGate.class.getName()).removeHandler(HANDLER);
        java.util.logging.Logger.getLogger(ManagementRoutes.class.getName()).removeHandler(HANDLER);
    }

    @BeforeEach
    void base() throws Exception {
        write(BASE);
        assertEquals(200, reload(SECRET).statusCode());
        logged.clear();
        modes.setCapture(CaptureState.RECORDING, "test");
    }

    @AfterEach
    void sleeping() {
        modes.setCapture(CaptureState.SLEEPING, "test");
    }

    private HttpResponse<String> reload(String authorization) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/rules/reload"))
                .POST(HttpRequest.BodyPublishers.noBody());
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> publicWrite(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + publicUrl.getPort() + path))
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
    }

    private List<String> lines(Level level) {
        return logged.stream().filter(r -> r.getLevel().equals(level)).map(LogRecord::getMessage).toList();
    }

    @Test
    void answersTheHashAndTheDiffAndUsesTheNewRules() throws Exception {
        write("""
                rules:
                  - path: /admin/realms/{realm}/users/{user}/lock
                    category: frozen
                    message: locked
                  - path: /realms/{realm}/custom/{thing}
                    category: frozen
                    message: custom frozen again
                  - path: /realms/{realm}/added/{thing}
                    category: frozen
                    message: added rule
                """);
        var response = reload(SECRET);
        assertEquals(200, response.statusCode(), response.body());
        JsonNode body = mapper.readTree(response.body());
        assertEquals(WriteRules.read(RULES).sha256(), body.path("sha256").asText());
        assertEquals(List.of(ALL + "/realms/{realm}/added/{thing}"), mapper.convertValue(body.path("added"), List.class));
        assertEquals(List.of(ALL + "/admin/realms/{realm}/groups/{group}/open-here"), mapper.convertValue(body.path("removed"), List.class));
        assertEquals(List.of(ALL + "/realms/{realm}/custom/{thing}"), mapper.convertValue(body.path("changed"), List.class));
        List<String> info = lines(Level.INFO);
        assertEquals(1, info.size(), info.toString());
        assertTrue(info.get(0).startsWith("Rules file " + RULES.toAbsolutePath() + " reloaded by "), info.get(0));
        assertTrue(info.get(0).contains(", SHA-256 " + body.path("sha256").asText() + ": added [\"" + ALL + "/realms/{realm}/added/{thing}\"], removed [\""
                + ALL + "/admin/realms/{realm}/groups/{group}/open-here\"], changed [\"" + ALL + "/realms/{realm}/custom/{thing}\"]"), info.get(0));

        assertTrue(publicWrite("/realms/r/added/x").body().contains("added rule"));
        assertTrue(publicWrite("/realms/r/custom/x").body().contains("custom frozen again"));
    }

    // R-STA-21
    @Test
    void aReloadRecordsTheHashInTheTimelineOnlyWhenItChanges() throws Exception {
        long before = rulesEntries().size();
        assertEquals(200, reload(SECRET).statusCode());
        assertEquals(before, rulesEntries().size(), "an unchanged file records nothing");

        write(BASE.replace("custom frozen", "custom frozen again"));
        assertEquals(200, reload(SECRET).statusCode());
        var entries = rulesEntries();
        assertEquals(before + 1, entries.size());
        assertEquals(WriteRules.read(RULES).sha256(), entries.get(entries.size() - 1).rulesHash());
        assertTrue(entries.get(entries.size() - 1).by() != null);
    }

    private List<Timeline.Entry> rulesEntries() {
        return modes.current().timeline().entries().stream().filter(e -> e.kind() == Timeline.Kind.RULES).toList();
    }

    @Test
    void anUnchangedFileAnswersEmptyLists() throws Exception {
        JsonNode body = mapper.readTree(reload(SECRET).body());
        assertEquals(0, body.path("added").size());
        assertEquals(0, body.path("removed").size());
        assertEquals(0, body.path("changed").size());
        assertEquals(64, body.path("sha256").asText().length());
    }

    @Test
    void anInvalidFileAnswers400AndKeepsTheOldRules() throws Exception {
        write("""
                rules:
                  - path: /realms/{realm}/custom/{thing}
                    category: frozen
                    response: unknown-name
                """);
        var response = reload(SECRET);
        assertEquals(400, response.statusCode(), response.body());
        JsonNode body = mapper.readTree(response.body());
        assertEquals("RULES_INVALID", body.path("code").asText());
        assertTrue(body.path("reason").asText().contains("unknown-name"), response.body());
        assertTrue(body.path("reason").asText().contains("custom/{thing}"), "the reason names the rule: " + response.body());
        assertTrue(!body.path("next").asText().isBlank());

        var refused = publicWrite("/realms/r/custom/x");
        assertEquals(409, refused.statusCode());
        assertTrue(refused.body().contains("custom frozen"), refused.body());
        assertEquals(List.of(), lines(Level.INFO).stream().filter(l -> l.startsWith("Rules file")).toList());
    }

    @Test
    void anUnreadableFileAnswers400() throws Exception {
        Files.delete(RULES);
        try {
            assertEquals("RULES_INVALID", mapper.readTree(assertStatus(reload(SECRET), 400).body()).path("code").asText());
        } finally {
            write(BASE);
        }
    }

    private static HttpResponse<String> assertStatus(HttpResponse<String> response, int status) {
        assertEquals(status, response.statusCode(), response.body());
        return response;
    }

    @Test
    void requiresTheSecret() throws Exception {
        assertEquals(401, reload(null).statusCode());
        assertEquals(401, reload("Bearer wrong").statusCode());
    }

    @Test
    void aReloadLetsTheNextRefusalLogAtOnce() throws Exception {
        publicWrite("/realms/r/custom/a");
        publicWrite("/realms/r/custom/b");
        assertEquals(1, refusalLines());
        assertEquals(200, reload(SECRET).statusCode());
        publicWrite("/realms/r/custom/c");
        assertEquals(2, refusalLines());
    }

    @Test
    void theControllerOffersTheValidatedRulesAndAHashThatMatches() throws Exception {
        var before = controllerRules.current().orElseThrow();
        write(BASE.replace("custom frozen", "custom frozen again"));
        assertEquals(200, reload(SECRET).statusCode());
        var after = controllerRules.current().orElseThrow();
        assertEquals(before.generation() + 1, after.generation());
        assertEquals(WriteRules.read(RULES).sha256(), after.sha256());
        assertEquals(after.sha256(), WriteRules.parse(after.text().getBytes(java.nio.charset.StandardCharsets.UTF_8), false).sha256());
        assertEquals(after.generation(), operatorRules.installed().version());

        assertEquals(200, reload(SECRET).statusCode());
        assertEquals(after.generation(), controllerRules.current().orElseThrow().generation(), "an unchanged file is not a new version");
    }

    @Test
    void anInvalidReloadKeepsTheControllersAndTheInstalledRules() throws Exception {
        var before = controllerRules.current().orElseThrow();
        write("rules: [");
        assertEquals(400, reload(SECRET).statusCode());
        var after = controllerRules.current().orElseThrow();
        assertEquals(before.generation(), after.generation());
        assertEquals(before.sha256(), after.sha256());
        assertEquals(before.sha256(), operatorRules.hash().orElseThrow());
    }

    private long refusalLines() {
        return lines(Level.INFO).stream().filter(l -> l.startsWith("Refused a write")).count()
                + lines(Level.WARNING).stream().filter(l -> l.startsWith("Refused a write")).count();
    }
}
