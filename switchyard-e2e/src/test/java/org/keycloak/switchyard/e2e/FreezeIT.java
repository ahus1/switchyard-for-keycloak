// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.TIMEOUT;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.otp;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * The proxy refuses the frozen and unknown writes while Switchyard records, so they reach neither cluster, lets the open writes and a SCIM
 * {@code PATCH} of a group's members pass and replicate, applies an operator's rules, and forwards all of them while Switchyard sleeps
 * (T-185, R-TST-2, R-PRX-53 … R-PRX-57).
 */
class FreezeIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private static final String DEFAULT_MESSAGE = "This change is paused while Keycloak is being upgraded; try again later or contact your administrator";
    private static final String PATCH_OP = "urn:ietf:params:scim:api:messages:2.0:PatchOp";
    private static final String UNKNOWN_KEY = "PUT /admin/realms/{realm}/switchyard-test/…";
    private static final String OPERATOR_MESSAGE = "The test's rule freezes this credential write";
    private static final String OPERATOR_RULES = """
            rules:
              - path: /admin/realms/{realm}/switchyard-test/users/{id}/credentials
                methods: [POST]
                category: frozen
                status: 403
                message: %s
              - path: /admin/realms/{realm}/switchyard-test/users/{id}/attributes/{name}
                methods: [PUT]
                category: open
            """.formatted(OPERATOR_MESSAGE);

    private static SwitchyardEnvironment environment;
    private static ControllerNode controller;
    private static ProxyNode proxy;
    private static KeycloakNode blue;
    private static KeycloakNode green;
    /** The admin REST API through the proxy, as the bootstrap admin service account. */
    private static AdminClient adminViaProxy;
    private static String clientId;
    private static String clientUuid;
    private static String clientSecret;
    private static String staffId;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    /**
     * Enables SCIM in the realm on both clusters and adds, on BLUE, which serves, a confidential client whose service account administers the realm
     * and protects UMA resources; its tokens carry the audience that SCIM requires from 26.7, the realm's SCIM base at the proxy's public URL (T-173).
     */
    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
        controller = environment.controller();
        proxy = environment.proxy();
        blue = environment.blueNode();
        green = environment.greenNode();
        adminViaProxy = new AdminClient(proxy.publicUrl(), environment.secrets().adminClientSecret());
        for (KeycloakNode node : List.of(blue, green)) {
            node.admin().put(REALM_PATH, Map.of("scimApiEnabled", true));
        }
        clientId = "freeze-" + UUID.randomUUID().toString().substring(0, 8);
        clientSecret = UUID.randomUUID().toString();
        clientUuid = blue.admin().create(REALM_PATH + "/clients", Map.of("clientId", clientId, "secret", clientSecret, "publicClient", false,
                "serviceAccountsEnabled", true, "authorizationServicesEnabled", true, "standardFlowEnabled", false,
                "protocolMappers", List.of(Map.of("name", "scim-audience", "protocol", "openid-connect", "protocolMapper", "oidc-audience-mapper",
                        "config", Map.of("included.custom.audience", proxy.publicUrl() + "/realms/" + SwitchyardEnvironment.REALM + "/scim/v2",
                                "access.token.claim", "true")))));
        String serviceAccount = blue.admin().get(REALM_PATH + "/clients/" + clientUuid + "/service-account-user").get("id").asText();
        String realmManagement = blue.admin().get(REALM_PATH + "/clients?clientId=realm-management").get(0).get("id").asText();
        JsonNode realmAdmin = blue.admin().get(REALM_PATH + "/clients/" + realmManagement + "/roles/realm-admin");
        blue.admin().post(REALM_PATH + "/users/" + serviceAccount + "/role-mappings/clients/" + realmManagement, List.of(realmAdmin));
        staffId = blue.admin().get(REALM_PATH + "/groups?search=staff&exact=true").get(0).get("id").asText();
    }

    @AfterAll
    static void stop() {
        if (blue == null) {
            return;
        }
        if (clientUuid != null) {
            blue.admin().delete(REALM_PATH + "/clients/" + clientUuid);
        }
        for (KeycloakNode node : List.of(blue, green)) {
            node.admin().put(REALM_PATH, Map.of("scimApiEnabled", false));
        }
    }

    @BeforeEach
    void recording() {
        environment.recordAgain();
        green = environment.greenNode();
    }

    @Test
    void refusesFrozenAndUnknownWritesWhileRecordingSoTheyReachNeitherCluster() {
        TestUser user = createUser(blue);
        awaitDelivered();
        String token = token();
        String initialAccess = initialAccessToken();
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Map<String, Long> refusedBefore = refused();

        HttpResponse<String> role = adminViaProxy.send("POST", REALM_PATH + "/roles", json(Map.of("name", "freeze-role-" + suffix)));
        String roleReference = assertRefused(role, 409, DEFAULT_MESSAGE);

        HttpResponse<String> registration = viaProxy("POST", "/clients-registrations/default", initialAccess, "application/json",
                json(Map.of("clientId", "freeze-dcr-" + suffix)));
        assertRefusedOAuth(registration, 409);

        HttpResponse<String> resource = viaProxy("POST", "/authz/protection/resource_set", token, "application/json",
                json(Map.of("name", "freeze-uma-" + suffix, "resource_scopes", List.of("view"))));
        assertRefusedOAuth(resource, 409);

        HttpResponse<String> rename = viaProxy("PATCH", "/scim/v2/Groups/" + staffId, token, "application/scim+json",
                json(Map.of("schemas", List.of(PATCH_OP), "Operations", List.of(Map.of("op", "replace", "path", "displayName", "value", "staff-" + suffix)))));
        assertRefused(rename, 409, DEFAULT_MESSAGE);

        HttpResponse<String> unknown = adminViaProxy.send("PUT", REALM_PATH + "/switchyard-test/users/" + user.id() + "/attributes/lastName", "Refused");
        assertNotEquals(roleReference, assertRefused(unknown, 409, DEFAULT_MESSAGE), "a reference per rule or key");
        HttpResponse<String> secondRole = adminViaProxy.send("POST", REALM_PATH + "/roles", json(Map.of("name", "freeze-role-2-" + suffix)));
        assertEquals(roleReference, assertRefused(secondRole, 409, DEFAULT_MESSAGE), "the same reference for the same rule");
        // the administrator finds the rule through the reference that the caller quotes (R-LOG-8)
        assertTrue(proxy.logs().lines().anyMatch(line -> line.contains("/admin/realms/{realm}/roles/**") && line.contains(roleReference)), roleReference);

        awaitDelivered();
        for (KeycloakNode node : List.of(blue, green)) {
            assertNull(node.admin().get(REALM_PATH + "/roles/freeze-role-" + suffix), "no role on " + node.name());
            assertTrue(node.admin().get(REALM_PATH + "/clients?clientId=freeze-dcr-" + suffix).isEmpty(), "no registered client on " + node.name());
            assertEquals("staff", node.admin().get(REALM_PATH + "/groups/" + staffId).get("name").asText(), "the group keeps its name on " + node.name());
            assertEquals("User", node.admin().get(REALM_PATH + "/users/" + user.id()).get("lastName").asText(), "the last name stays on " + node.name());
        }
        assertEquals("[]", resources(blue, token, "freeze-uma-" + suffix).toString(), "no UMA resource on BLUE");

        // the proxy reports its counts in its next poll, so the status shows them a moment later
        Await.until(TIMEOUT, "the proxy's refused writes in the status", () -> {
            Map<String, Long> after = refused();
            return count(after, "STRUCTURAL_FREEZE") - count(refusedBefore, "STRUCTURAL_FREEZE") == 4
                    && count(after, "UMA_FREEZE") - count(refusedBefore, "UMA_FREEZE") == 1
                    && count(after, "UNKNOWN_WRITE") - count(refusedBefore, "UNKNOWN_WRITE") == 1;
        });
    }

    @Test
    void letsOpenWritesAndScimMembershipPassAndReplicate() {
        TestUser user = createUser(blue);
        awaitDelivered();
        String token = token();

        assertEquals(204, updateFirstName(user.id(), "Open").statusCode());

        HttpResponse<String> members = viaProxy("PATCH", "/scim/v2/Groups/" + staffId, token, "application/scim+json",
                json(Map.of("schemas", List.of(PATCH_OP), "Operations", List.of(Map.of("op", "add", "path", "members", "value", List.of(Map.of("value", user.id())))))));
        assertEquals(2, members.statusCode() / 100, members.body());

        // a UMA permission request stays open: it only issues a ticket (R-PRX-55)
        String resourceId = createResource(blue, token, "freeze-ticket-" + UUID.randomUUID());
        HttpResponse<String> permission = viaProxy("POST", "/authz/protection/permission", token, "application/json",
                json(List.of(Map.of("resource_id", resourceId, "resource_scopes", List.of("view")))));
        assertEquals(201, permission.statusCode(), permission.body());
        assertTrue(read(permission.body()).has("ticket"), permission.body());

        awaitDelivered();
        assertEquals("Open", green.admin().get(REALM_PATH + "/users/" + user.id()).get("firstName").asText(), "the user write replicates");
        assertTrue(groupNames(green, user.id()).contains("staff"), "the membership replicates");
    }

    @Test
    void appliesAnOperatorsRulesThatFreezeAndOpenCustomEndpoints() {
        TestUser user = createUser(blue);
        awaitDelivered();
        try {
            HttpResponse<String> reload = controller.replaceRules(OPERATOR_RULES);
            assertEquals(200, reload.statusCode(), reload.body());
            assertEquals(2, controller.status().get("writes").get("rules").get("rules").size());

            HttpResponse<String> frozen = adminViaProxy.send("POST", REALM_PATH + "/switchyard-test/users/" + user.id() + "/credentials",
                    json(otp("JBSWY3DPEHPK3PXP", "totp", "frozen")));
            assertRefused(frozen, 403, OPERATOR_MESSAGE);

            HttpResponse<String> open = adminViaProxy.send("PUT", REALM_PATH + "/switchyard-test/users/" + user.id() + "/attributes/lastName", "Passed");
            assertEquals(204, open.statusCode(), open.body());

            awaitDelivered();
            for (KeycloakNode node : List.of(blue, green)) {
                assertFalse(credentialTypes(node, user.id()).contains("otp"), "no frozen credential on " + node.name());
            }
            assertEquals("Passed", green.admin().get(REALM_PATH + "/users/" + user.id()).get("lastName").asText(), "the open write replicates");
        } finally {
            assertEquals(200, controller.replaceRules(ControllerNode.EMPTY_RULES).statusCode());
        }
    }

    @Test
    void forwardsAllWritesWhileAsleepAndCountsTheUnknownOne() {
        TestUser user = createUser(blue);
        awaitDelivered();
        String token = token();
        String initialAccess = initialAccessToken();
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        List<Runnable> cleanup = new ArrayList<>();
        controller.capture("SLEEPING");
        try {
            awaitCapture("SLEEPING");

            HttpResponse<String> role = adminViaProxy.send("POST", REALM_PATH + "/roles", json(Map.of("name", "freeze-role-" + suffix)));
            assertEquals(201, role.statusCode(), role.body());
            cleanup.add(() -> blue.admin().delete(REALM_PATH + "/roles/freeze-role-" + suffix));

            HttpResponse<String> registration = viaProxy("POST", "/clients-registrations/default", initialAccess, "application/json",
                    json(Map.of("clientId", "freeze-dcr-" + suffix)));
            assertEquals(201, registration.statusCode(), registration.body());
            cleanup.add(() -> blue.admin().delete(REALM_PATH + "/clients/" + read(registration.body()).get("id").asText()));

            HttpResponse<String> resource = viaProxy("POST", "/authz/protection/resource_set", token, "application/json",
                    json(Map.of("name", "freeze-uma-" + suffix, "resource_scopes", List.of("view"))));
            assertEquals(201, resource.statusCode(), resource.body());

            cleanup.add(() -> renameStaff("staff"));
            assertEquals(200, renameStaffViaProxy(token, "staff-" + suffix).statusCode());
            assertEquals("staff-" + suffix, blue.admin().get(REALM_PATH + "/groups/" + staffId).get("name").asText());
            assertEquals(200, renameStaffViaProxy(token, "staff").statusCode());

            assertEquals(204, updateFirstName(user.id(), "Asleep").statusCode());
            HttpResponse<String> members = viaProxy("PATCH", "/scim/v2/Groups/" + staffId, token, "application/scim+json",
                    json(Map.of("schemas", List.of(PATCH_OP), "Operations", List.of(Map.of("op", "add", "path", "members", "value", List.of(Map.of("value", user.id())))))));
            assertEquals(2, members.statusCode() / 100, members.body());

            assertEquals(200, controller.replaceRules(OPERATOR_RULES).statusCode());
            HttpResponse<String> credential = adminViaProxy.send("POST", REALM_PATH + "/switchyard-test/users/" + user.id() + "/credentials",
                    json(otp("JBSWY3DPEHPK3PXP", "totp", "asleep")));
            assertEquals(200, credential.statusCode(), credential.body());
            assertEquals(200, controller.replaceRules(ControllerNode.EMPTY_RULES).statusCode());

            long unknownBefore = unknown();
            HttpResponse<String> unknown = adminViaProxy.send("PUT", REALM_PATH + "/switchyard-test/users/" + user.id() + "/attributes/lastName", "Asleep");
            assertEquals(204, unknown.statusCode(), unknown.body());
            assertEquals("Asleep", blue.admin().get(REALM_PATH + "/users/" + user.id()).get("lastName").asText());
            Await.until(TIMEOUT, "the unknown write in the status", () -> unknown() == unknownBefore + 1);

            JsonNode warning = null;
            for (JsonNode check : controller.preflight().get("checks")) {
                if (check.get("code").asText().equals("UNKNOWN_WRITES")) {
                    warning = check;
                }
            }
            assertTrue(warning != null && warning.get("status").asText().equals("WARN") && warning.get("detail").asText().contains(UNKNOWN_KEY),
                    "the preflight warns of the unknown write: " + warning);
        } finally {
            controller.replaceRules(ControllerNode.EMPTY_RULES);
            environment.recordAgain();
            green = environment.greenNode();
            cleanup.forEach(Runnable::run);
        }
    }

    private static void awaitCapture(String state) {
        Await.until(TIMEOUT, "both clusters " + state, () -> {
            JsonNode targets = controller.status().get("targets");
            return state.equals(targets.get("BLUE").get("capture").path("state").asText())
                    && state.equals(targets.get("GREEN").get("capture").path("state").asText());
        });
    }

    /** Asserts a refusal in the admin API's format that holds only the message and a reference, and returns the reference (R-PRX-59, R-LOG-8). */
    private static String assertRefused(HttpResponse<String> response, int status, String message) {
        assertEquals(status, response.statusCode(), response.body());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(null), response.body());
        JsonNode body = read(response.body());
        assertEquals(List.of("errorMessage"), fieldNames(body), response.body());
        return reference(body.get("errorMessage").asText(), message);
    }

    /** Asserts a refusal in the OAuth style of dynamic client registration and the protection API (R-PRX-59). */
    private static void assertRefusedOAuth(HttpResponse<String> response, int status) {
        assertEquals(status, response.statusCode(), response.body());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(null), response.body());
        JsonNode body = read(response.body());
        assertEquals(List.of("error", "error_description"), fieldNames(body), response.body());
        assertEquals("temporarily_unavailable", body.get("error").asText());
        reference(body.get("error_description").asText(), DEFAULT_MESSAGE);
    }

    private static String reference(String text, String message) {
        Matcher matcher = Pattern.compile(Pattern.quote(message) + " \\(reference ([0-9a-f]{8})\\)").matcher(text);
        assertTrue(matcher.matches(), text);
        return matcher.group(1);
    }

    private static List<String> fieldNames(JsonNode body) {
        List<String> names = new ArrayList<>();
        body.fieldNames().forEachRemaining(names::add);
        return names;
    }

    /** The refused writes per code, summed over the proxies' latest samples; they count from each proxy's wake, so the sum is only used as a difference. */
    private static Map<String, Long> refused() {
        Map<String, Long> sum = new java.util.HashMap<>();
        for (JsonNode member : controller.status().path("controller").path("proxies")) {
            member.path("counters").path("refused").fields().forEachRemaining(e -> sum.merge(e.getKey(), e.getValue().asLong(), Long::sum));
        }
        return sum;
    }

    private static long count(Map<String, Long> refused, String code) {
        return refused.getOrDefault(code, 0L);
    }

    private static long unknown() {
        return controller.status().path("writes").path("unknown").path(UNKNOWN_KEY).asLong();
    }

    private static HttpResponse<String> updateFirstName(String userId, String firstName) {
        JsonNode representation = adminViaProxy.get(REALM_PATH + "/users/" + userId);
        ((ObjectNode) representation).put("firstName", firstName);
        return adminViaProxy.send("PUT", REALM_PATH + "/users/" + userId, representation.toString());
    }

    private static HttpResponse<String> renameStaffViaProxy(String token, String name) {
        return viaProxy("PATCH", "/scim/v2/Groups/" + staffId, token, "application/scim+json",
                json(Map.of("schemas", List.of(PATCH_OP), "Operations", List.of(Map.of("op", "replace", "path", "displayName", "value", name)))));
    }

    private static void renameStaff(String name) {
        JsonNode group = blue.admin().get(REALM_PATH + "/groups/" + staffId);
        if (!name.equals(group.get("name").asText())) {
            ((ObjectNode) group).put("name", name);
            blue.admin().put(REALM_PATH + "/groups/" + staffId, group);
        }
    }

    private static List<String> groupNames(KeycloakNode node, String userId) {
        List<String> names = new ArrayList<>();
        node.admin().get(REALM_PATH + "/users/" + userId + "/groups").forEach(group -> names.add(group.get("name").asText()));
        return names;
    }

    private static List<String> credentialTypes(KeycloakNode node, String userId) {
        List<String> types = new ArrayList<>();
        node.admin().get(REALM_PATH + "/users/" + userId + "/credentials").forEach(credential -> types.add(credential.get("type").asText()));
        return types;
    }

    /** An access token of the test's client from BLUE directly; its issuer is the proxy's public URL, as BLUE's hostname. */
    private static String token() {
        String form = "grant_type=client_credentials&client_id=" + clientId + "&client_secret=" + URLEncoder.encode(clientSecret, StandardCharsets.UTF_8);
        HttpResponse<String> response = send(HttpRequest.newBuilder(URI.create(blue.baseUrl() + "/realms/" + SwitchyardEnvironment.REALM + "/protocol/openid-connect/token"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)));
        assertEquals(200, response.statusCode(), response.body());
        return read(response.body()).get("access_token").asText();
    }

    /** An initial access token for dynamic client registration, from BLUE's admin API directly. */
    private static String initialAccessToken() {
        HttpResponse<String> response = blue.admin().send("POST", REALM_PATH + "/clients-initial-access", json(Map.of("count", 5, "expiration", 600)));
        assertEquals(2, response.statusCode() / 100, response.body());
        return read(response.body()).get("token").asText();
    }

    private static String createResource(KeycloakNode node, String token, String name) {
        HttpResponse<String> response = send(HttpRequest.newBuilder(URI.create(node.baseUrl() + "/realms/" + SwitchyardEnvironment.REALM + "/authz/protection/resource_set"))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json(Map.of("name", name, "resource_scopes", List.of("view"))))));
        assertEquals(201, response.statusCode(), response.body());
        return read(response.body()).get("_id").asText();
    }

    private static JsonNode resources(KeycloakNode node, String token, String name) {
        HttpResponse<String> response = send(HttpRequest.newBuilder(URI.create(node.baseUrl() + "/realms/" + SwitchyardEnvironment.REALM
                        + "/authz/protection/resource_set?exactName=true&name=" + URLEncoder.encode(name, StandardCharsets.UTF_8)))
                .header("Authorization", "Bearer " + token)
                .GET());
        assertEquals(200, response.statusCode(), response.body());
        return read(response.body());
    }

    /** Sends a request to a path below the realm through the proxy's public listener. */
    private static HttpResponse<String> viaProxy(String method, String path, String token, String contentType, String body) {
        return send(HttpRequest.newBuilder(URI.create(proxy.publicUrl() + "/realms/" + SwitchyardEnvironment.REALM + path))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", contentType)
                .method(method, HttpRequest.BodyPublishers.ofString(body)));
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) {
        try {
            return HTTP.send(request.timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static String json(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static JsonNode read(String body) {
        try {
            return MAPPER.readTree(body);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
