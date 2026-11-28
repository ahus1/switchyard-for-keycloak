// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.freeze;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.keycloak.switchyard.proxy.freeze.WriteRules.Category;
import org.keycloak.switchyard.proxy.freeze.WriteRules.InvalidRulesException;

class WriteRulesTest {

    private static final String EXAMPLE = """
            responses:
              scim-refusal:
                status: 409
                mediaType: application/scim+json
                body: '{"status":"409"}'
            rules:
              - path: /realms/{realm}/my-extension/**
                methods: [POST, PUT]
                category: open
              - path: /admin/realms/{realm}/my-admin-extension/**
                category: frozen
                response: scim-refusal
            """;

    private static WriteRules parse(String yaml) {
        return WriteRules.parse(yaml.getBytes(StandardCharsets.UTF_8), false);
    }

    private static String error(String yaml) {
        return assertThrows(InvalidRulesException.class, () -> parse(yaml)).getMessage();
    }

    private static String rule(String body) {
        return "rules:\n  - " + body.replace("\n", "\n    ") + "\n";
    }

    @Test
    void parsesTheFormat() {
        WriteRules rules = parse(EXAMPLE);
        assertEquals(2, rules.rules().size());
        var first = rules.rules().get(0);
        assertEquals("POST,PUT /realms/{realm}/my-extension/**", first.name());
        assertEquals(Category.OPEN, first.category());
        assertTrue(first.response().isEmpty());
        var second = rules.rules().get(1);
        assertEquals(WriteRules.WRITE_METHODS, second.methods());
        assertEquals(Category.FROZEN, second.category());
        assertEquals(409, second.response().status());
        assertEquals("application/scim+json", second.response().mediaType());
        assertEquals(64, rules.sha256().length());
    }

    @Test
    void ownFieldsOnAFrozenRule() {
        var rule = parse(rule("path: /admin/x\ncategory: frozen\nstatus: 423\nmessage: nope")).rules().get(0);
        assertEquals(423, rule.response().status());
        assertEquals("nope", rule.response().message());
    }

    @Test
    void acceptsAnEmptyRulesList() {
        assertTrue(parse("rules: []").rules().isEmpty());
    }

    @Test
    void namedResponsesAreDefinedOnceAndShared() {
        WriteRules rules = parse("""
                responses:
                  r: {status: 503, message: wait}
                rules:
                  - {path: /admin/a, category: frozen, response: r}
                  - {path: /admin/b, category: frozen, response: r}
                """);
        assertEquals(rules.rules().get(0).response(), rules.rules().get(1).response());
        assertEquals(503, rules.responses().get("r").status());
    }

    @Test
    void refusesEachInvalidFile() {
        assertTrue(error("[]").contains("mapping"));
        assertTrue(error("rules: []\nother: 1").contains("unknown field \"other\""));
        assertTrue(error("responses: {}").contains("no rules key"));
        assertTrue(error("rules: x").contains("rules must be a list"));
        assertTrue(error("rules: [").contains("not valid YAML"));
        assertTrue(error("rules: []\nrules: []").contains("not valid YAML"));
        assertTrue(error(rule("category: open")).contains("path is missing"));
        assertTrue(error(rule("path: /a/b\ncategory: open\nfoo: 1")).contains("unknown field \"foo\""));
        assertTrue(error(rule("path: /a\ncategory: maybe")).contains("unknown category \"maybe\""));
        assertTrue(error(rule("path: /a")).contains("category is missing"));
        assertTrue(error(rule("path: /a\nmethods: [GET]\ncategory: open")).contains("unknown method \"GET\""));
        assertTrue(error(rule("path: /a\nmethods: []\ncategory: open")).contains("methods must be a non-empty list"));
        assertTrue(error(rule("path: /a\ncategory: frozen\nstatus: 399")).contains("status must be an integer from 400 to 599"));
        assertTrue(error(rule("path: /a\ncategory: frozen\nstatus: 600")).contains("status must be an integer from 400 to 599"));
        assertTrue(error(rule("path: /a\ncategory: frozen\nstatus: '409'")).contains("status must be an integer"));
        assertTrue(error(rule("path: /a\ncategory: frozen\nmediaType: text/plain")).contains("mediaType and body come together"));
        assertTrue(error(rule("path: /a\ncategory: frozen\nbody: x")).contains("mediaType and body come together"));
        assertTrue(error(rule("path: /a\ncategory: open\nstatus: 409")).contains("an open rule sets no"));
        assertTrue(error(rule("path: /a\ncategory: frozen\nresponse: nope")).contains("unknown response \"nope\""));
        assertTrue(error("responses: {r: {status: 409}}\n" + rule("path: /a\ncategory: frozen\nresponse: r\nmessage: m"))
                .contains("not both"));
        assertTrue(error("responses: {r: {foo: 1}}\nrules: []").contains("response \"r\": unknown field \"foo\""));
        assertTrue(error("responses: {r: {status: 200}}\nrules: []").contains("status must be an integer from 400 to 599"));
        assertTrue(error("responses: {r: {mediaType: a/b}}\nrules: []").contains("come together"));
    }

    @Test
    void refusesBadPatterns() {
        for (String path : new String[] {"a/b", "/", "/a//b", "/a/", "/a/**/b", "/**/a", "/a/b**", "/a/x**", "/a/{", "/a/{x}y", "/a/{}", "/a/}"}) {
            String message = error(rule("path: '" + path + "'\ncategory: open"));
            assertTrue(message.startsWith("rule 1") && message.contains("path"), path + ": " + message);
        }
    }

    @Test
    void refusesTwoRulesWithTheSameNameAndNamesTheRule() {
        String message = error("""
                rules:
                  - {path: /a/b, methods: [PUT, POST], category: open}
                  - {path: /a/b, methods: [POST, PUT], category: frozen}
                """);
        assertTrue(message.contains("rule 2 (\"POST,PUT /a/b\")") && message.contains("same path and methods"), message);
    }

    @Test
    void quotesWhatTheFileContains() {
        String message = error(rule("path: /a\ncategory: \"x\\ny\""));
        assertTrue(message.contains("\"x\\u000ay\""), message);
        assertFalse(message.contains("\n"));
    }

    @Test
    void refusesAnchorsAndAliases() {
        assertTrue(error("""
                shared: &r {status: 409}
                rules: []
                """).contains("anchor or alias"));
        assertTrue(error("""
                rules:
                  - &a {path: /a, category: open}
                """).contains("anchor or alias"));
        assertTrue(error("""
                x: &a open
                rules:
                  - {path: /a, category: *a}
                """).contains("anchor or alias"));
    }

    @Test
    void refusesAFileOverOneMiB() throws IOException {
        byte[] big = ("rules: []\n#" + "x".repeat(WriteRules.MAX_BYTES)).getBytes(StandardCharsets.UTF_8);
        var e = assertThrows(InvalidRulesException.class, () -> WriteRules.parse(big, false));
        assertTrue(e.getMessage().contains("larger than 1 MiB"));
        byte[] exact = new byte[WriteRules.MAX_BYTES];
        java.util.Arrays.fill(exact, (byte) ' ');
        System.arraycopy("rules: []".getBytes(StandardCharsets.UTF_8), 0, exact, 0, 9);
        assertTrue(WriteRules.parse(exact, false).rules().isEmpty());
    }

    @Test
    void readsAFileAndRefusesALargeOne(@TempDir Path dir) throws IOException {
        Path file = Files.writeString(dir.resolve("rules.yaml"), EXAMPLE);
        assertEquals(2, WriteRules.read(file).rules().size());
        Files.write(file, new byte[WriteRules.MAX_BYTES + 1]);
        assertThrows(InvalidRulesException.class, () -> WriteRules.read(file));
    }

    @Test
    void theHashIsOfTheBytes() {
        assertEquals(parse(EXAMPLE).sha256(), parse(EXAMPLE).sha256());
        assertFalse(parse(EXAMPLE).sha256().equals(parse(EXAMPLE + "# x\n").sha256()));
    }

    @Test
    void operatorFileRefusesTheBuiltInFieldsAndBuiltinAcceptsThem() {
        String yaml = rule("path: /a\ncategory: frozen\ncode: UMA_FREEZE\nerrorStyle: oauth");
        assertTrue(error(yaml).contains("unknown field \"code\""));
        var rule = WriteRules.parseBuiltin(new java.io.ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))).rules().get(0);
        assertEquals("UMA_FREEZE", rule.code());
        assertEquals("oauth", rule.errorStyle());
        assertThrows(InvalidRulesException.class, () -> WriteRules.parseBuiltin(new java.io.ByteArrayInputStream(
                rule("path: /a\ncategory: frozen\nerrorStyle: other").getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    void matchesSegmentsInOrderAndTheFirstWins() {
        WriteRules rules = parse("""
                rules:
                  - {path: "/realms/{realm}/ext/open", methods: [POST], category: open}
                  - {path: "/realms/{realm}/ext/**", category: frozen}
                  - {path: "/realms/{realm}/ext/open", category: open}
                  - {path: "/admin/{x}", methods: [DELETE], category: frozen}
                """);
        assertEquals(Category.OPEN, match(rules, "POST", "realms", "r", "ext", "open").category());
        assertEquals(Category.FROZEN, match(rules, "PUT", "realms", "r", "ext", "open").category());
        assertEquals(Category.FROZEN, match(rules, "POST", "realms", "r", "ext").category());
        assertEquals(Category.FROZEN, match(rules, "POST", "realms", "r", "ext", "a", "b", "c").category());
        assertTrue(rules.match("POST", List.of("realms", "r")).isEmpty());
        assertTrue(rules.match("POST", List.of("realms", "r", "other")).isEmpty());
        assertTrue(rules.match("GET", List.of("realms", "r", "ext")).isEmpty());
        assertTrue(rules.match("DELETE", List.of("admin")).isEmpty());
        assertTrue(rules.match("DELETE", List.of("admin", "a", "b")).isEmpty());
        assertEquals(Category.FROZEN, match(rules, "DELETE", "admin", "a").category());
    }

    @Test
    void aLoneRestMatchesEverythingUnderThePrefixAndLiteralsAreCaseSensitive() {
        WriteRules rules = parse(rule("path: /admin/**\ncategory: frozen"));
        assertTrue(rules.match("POST", List.of("admin")).isPresent());
        assertTrue(rules.match("POST", List.of("Admin")).isEmpty());
        assertTrue(rules.match("POST", List.of()).isEmpty());
    }

    @Test
    void theOperatorFileOfTheStartIsLoadedOrRefused(@TempDir Path dir) throws IOException {
        assertTrue(OperatorRules.load(Optional.empty()).isEmpty());
        Path file = Files.writeString(dir.resolve("rules.yaml"), EXAMPLE);
        assertEquals(2, OperatorRules.load(Optional.of(file.toString())).orElseThrow().rules().size());
        Files.writeString(file, "rules: [");
        var e = assertThrows(IllegalStateException.class, () -> OperatorRules.load(Optional.of(file.toString())));
        assertTrue(e.getMessage().contains(file.toString()) && e.getMessage().contains("not valid YAML"), e.getMessage());
        assertThrows(IllegalStateException.class, () -> OperatorRules.load(Optional.of(dir.resolve("missing.yaml").toString())));
    }

    private static WriteRules.Rule match(WriteRules rules, String method, String... segments) {
        return rules.match(method, List.of(segments)).orElseThrow();
    }
}
