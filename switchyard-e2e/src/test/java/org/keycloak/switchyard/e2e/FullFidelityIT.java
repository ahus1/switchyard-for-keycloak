// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.TIMEOUT;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitNoBacklog;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/**
 * The full fidelity scenario (R-E2E-3): a user with every replicated feature, its login, self-service changes, a switch to {@code GREEN}
 * and back, with both clusters' admin API showing the same state after each step.
 * <p>
 * Like {@link EndToEndIT}, it runs on a fresh clone and {@code GREEN} (D-12), which stays for the following tests.
 */
class FullFidelityIT {

    private static final String CONSENT_CLIENT = "switchyard-consent";
    private static final String APP_CLIENT = SwitchyardEnvironment.CLIENT_ID;
    private static final String IDP = "partner-idp";
    private static final String ORGANIZATION = "acme";
    private static final String OTP_SECRET = "switchyard-otp-secret";

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    @Test
    void everyFeatureOfAUserIsTheSameOnBothClustersAfterEachStep() {
        ProxyNode proxy = environment.proxy();
        KeycloakNode blueNode = environment.blueNode();
        String clientSecret = environment.secrets().clientSecret();
        AdminClient admin = new AdminClient(environment.publicUrl(), environment.secrets().adminPassword());
        assertEquals("BLUE", proxy.status().get("mode").asText());

        // The attribute is outside the user profile, so the admin API accepts it only with this policy; the clone copies it to GREEN.
        String profilePath = REALM_PATH + "/users/profile";
        JsonNode originalProfile = blueNode.admin().get(profilePath);
        ObjectNode profile = originalProfile.deepCopy();
        profile.put("unmanagedAttributePolicy", "ADMIN_EDIT");
        blueNode.admin().put(profilePath, profile);

        environment.stopGreen();
        Await.until(TIMEOUT, "the proxy sees GREEN as not ready", () -> !proxy.status().get("targets").get("GREEN").get("ready").asBoolean());
        environment.cloneBlueDatabase();
        KeycloakNode greenNode = environment.startGreen();
        awaitNoBacklog();
        try {
            // Step 1
            String username = "full-" + UUID.randomUUID();
            String password = "pw-" + UUID.randomUUID();
            String userId = admin.create(REALM_PATH + "/users", Map.of("username", username, "enabled", true, "email", username + "@example.org",
                    "emailVerified", true, "firstName", "Full", "lastName", "Fidelity", "attributes", Map.of("department", List.of("upgrades")),
                    "requiredActions", List.of("UPDATE_PROFILE"),
                    "credentials", List.of(
                            Map.of("type", "password", "value", password, "temporary", false),
                            Map.of("type", "otp", "userLabel", "phone", "secretData", "{\"value\":\"" + OTP_SECRET + "\"}",
                                    "credentialData", "{\"subType\":\"totp\",\"digits\":6,\"counter\":0,\"period\":30,\"algorithm\":\"HmacSHA1\"}"))));
            String path = REALM_PATH + "/users/" + userId;
            admin.post(path + "/role-mappings/realm", List.of(admin.get(REALM_PATH + "/roles/switchyard-user")));
            String appId = clientId(admin, APP_CLIENT);
            admin.post(path + "/role-mappings/clients/" + appId, List.of(admin.get(REALM_PATH + "/clients/" + appId + "/roles/viewer")));
            admin.put(path + "/groups/" + groupId(admin, "staff"), Map.of());
            admin.post(path + "/federated-identity/" + IDP, Map.of("identityProvider", IDP, "userId", "idp-" + userId, "userName", username));
            String organizationId = organizationId(admin);
            admin.post(REALM_PATH + "/organizations/" + organizationId + "/members", userId);
            String organizationGroupId = admin.get(REALM_PATH + "/organizations/" + organizationId + "/groups").get(0).get("id").asText();
            admin.put(REALM_PATH + "/organizations/" + organizationId + "/groups/" + organizationGroupId + "/members/" + userId, Map.of());
            assertSameState(userId, "step 1");
            String otpCredentialId = credentialId(blueNode, userId, "otp");
            assertTrue(state(greenNode, userId).get("organization").contains("/engineering"), "the organization group on GREEN");

            // Step 2: an online login, then the offline token with the SSO session, so that both session forms exist (see CaptureIT).
            Browser browser = new Browser(proxy.publicUrl(), proxy.publicUrl()).client(CONSENT_CLIENT).otpSecret(OTP_SECRET);
            JsonNode online = browser.login(username, password, clientSecret);
            String sid = Browser.claims(online.get("refresh_token").asText()).get("sid").asText();
            JsonNode offline = browser.scope("openid offline_access").redeem(Browser.codeOf(browser.authorizeWithSso()), clientSecret);
            assertEquals("Offline", Browser.claims(offline.get("refresh_token").asText()).get("typ").asText());
            assertSameState(userId, "step 2");
            Map<String, String> afterLogin = state(greenNode, userId);
            assertTrue(afterLogin.get("sessions").contains(sid + " online"), afterLogin.get("sessions"));
            assertTrue(afterLogin.get("sessions").contains(sid + " offline"), afterLogin.get("sessions"));
            assertTrue(afterLogin.get("consents").contains(CONSENT_CLIENT), afterLogin.get("consents"));
            assertTrue(greenNode.admin().get(path).get("requiredActions").isEmpty(), "the required action is done on GREEN");

            // Step 3
            String accessToken = offline.get("access_token").asText();
            browser.updateFirstName(accessToken, "Updated");
            browser.removeCredential(accessToken, otpCredentialId);
            assertSameState(userId, "step 3");
            assertEquals("Updated", greenNode.admin().get(path).get("firstName").asText());
            assertNull(credentialId(greenNode, userId, "otp"), "no OTP credential on GREEN");

            // Step 4: GREEN's clock runs ahead (D-11), so the refresh moves the last refresh time without waiting.
            proxy.cutover("DRAINING_TO_GREEN");
            proxy.cutover("GREEN");
            long refreshedBefore = offlineSession(blueNode, userId, sid).get("lastAccess").asLong();
            greenNode.setTimeOffset(10);
            JsonNode refreshed;
            try {
                refreshed = browser.refresh(offline.get("refresh_token").asText(), clientSecret);
            } finally {
                greenNode.setTimeOffset(0);
            }
            assertEquals(sid, Browser.claims(refreshed.get("refresh_token").asText()).get("sid").asText());
            awaitNoBacklog();
            assertTrue(offlineSession(blueNode, userId, sid).get("lastAccess").asLong() > refreshedBefore, "BLUE has the later refresh time");
            assertSameState(userId, "step 4");

            // Step 5
            browser.revokeConsent(refreshed.get("access_token").asText(), CONSENT_CLIENT);
            awaitNoBacklog();
            assertNull(offlineSession(blueNode, userId, sid), "no offline session on BLUE");
            assertEquals("", state(blueNode, userId).get("consents"), "no consent on BLUE");
            assertSameState(userId, "step 5");

            // Step 6
            admin.post(path + "/logout", Map.of());
            awaitNoBacklog();
            assertEquals("", state(blueNode, userId).get("sessions"), "no session on BLUE");
            assertSameState(userId, "step 6");

            // Step 7
            proxy.cutover("DRAINING_TO_BLUE");
            proxy.cutover("BLUE");
            admin.delete(path);
            awaitNoBacklog();
            assertNull(greenNode.admin().get(path), "no user on GREEN");
        } finally {
            awaitNoBacklog();
            String mode = proxy.status().get("mode").asText();
            if (mode.equals("GREEN")) {
                proxy.cutover("DRAINING_TO_BLUE");
            }
            if (!mode.equals("BLUE")) {
                proxy.cutover("BLUE");
            }
            for (KeycloakNode node : List.of(blueNode, greenNode)) {
                node.admin().put(profilePath, originalProfile);
            }
        }
    }

    /** Asserts that both clusters' admin API shows the same state of the user, once the queue has drained. */
    private static void assertSameState(String userId, String step) {
        awaitNoBacklog();
        Map<String, String> blue = state(environment.blueNode(), userId);
        Map<String, String> green = state(environment.greenNode(), userId);
        assertEquals(blue, green, step);
    }

    /**
     * The state of a user that the clusters must agree on: the representation, credentials in order, role mappings, groups,
     * the organization with its membership type and groups, identity provider links, consents by client and scopes (D-22),
     * and the sessions with their offline flag and clients.
     */
    private static Map<String, String> state(KeycloakNode node, String userId) {
        AdminClient admin = node.admin();
        String path = REALM_PATH + "/users/" + userId;
        Map<String, String> state = new TreeMap<>();
        // The access field holds the caller's permissions, and Keycloak 26.8 adds one.
        JsonNode user = admin.get(path);
        if (user != null) {
            ((ObjectNode) user).remove("access");
        }
        state.put("user", String.valueOf(user));
        state.put("credentials", String.valueOf(admin.get(path + "/credentials")));
        state.put("roles", String.valueOf(admin.get(path + "/role-mappings")));
        state.put("groups", String.valueOf(admin.get(path + "/groups")));
        state.put("links", String.valueOf(admin.get(path + "/federated-identity")));

        String organizationId = organizationId(admin);
        JsonNode member = admin.get(REALM_PATH + "/organizations/" + organizationId + "/members/" + userId);
        state.put("organization", member == null ? "" : member.get("membershipType").asText() + " "
                + texts(admin.get(REALM_PATH + "/organizations/" + organizationId + "/members/" + userId + "/groups"), "path"));

        List<String> consents = new ArrayList<>();
        JsonNode grants = admin.get(path + "/consents");
        if (grants != null) {
            grants.forEach(consent -> consents.add(consent.get("clientId").asText() + " "
                    + new TreeSet<>(texts(consent.get("grantedClientScopes"), null))));
        }
        state.put("consents", String.join(", ", new TreeSet<>(consents)));

        TreeSet<String> sessions = new TreeSet<>();
        addSessions(sessions, admin.get(path + "/sessions"), "online");
        for (String client : List.of(APP_CLIENT, CONSENT_CLIENT)) {
            addSessions(sessions, admin.get(path + "/offline-sessions/" + clientId(admin, client)), "offline");
        }
        state.put("sessions", String.join(", ", sessions));
        return state;
    }

    private static void addSessions(TreeSet<String> sessions, JsonNode list, String kind) {
        if (list != null) {
            list.forEach(session -> {
                TreeSet<String> clients = new TreeSet<>();
                session.path("clients").forEach(client -> clients.add(client.asText()));
                sessions.add(session.get("id").asText() + " " + kind + " " + clients);
            });
        }
    }

    private static JsonNode offlineSession(KeycloakNode node, String userId, String sid) {
        JsonNode sessions = node.admin().get(REALM_PATH + "/users/" + userId + "/offline-sessions/" + clientId(node.admin(), CONSENT_CLIENT));
        if (sessions != null) {
            for (JsonNode session : sessions) {
                if (session.get("id").asText().equals(sid)) {
                    return session;
                }
            }
        }
        return null;
    }

    private static String credentialId(KeycloakNode node, String userId, String type) {
        for (JsonNode credential : node.admin().get(REALM_PATH + "/users/" + userId + "/credentials")) {
            if (credential.get("type").asText().equals(type)) {
                return credential.get("id").asText();
            }
        }
        return null;
    }

    private static String clientId(AdminClient admin, String clientId) {
        return admin.get(REALM_PATH + "/clients?clientId=" + clientId).get(0).get("id").asText();
    }

    private static String groupId(AdminClient admin, String name) {
        for (JsonNode group : admin.get(REALM_PATH + "/groups")) {
            if (group.get("name").asText().equals(name)) {
                return group.get("id").asText();
            }
        }
        throw new IllegalStateException("No group " + name);
    }

    private static String organizationId(AdminClient admin) {
        for (JsonNode organization : admin.get(REALM_PATH + "/organizations")) {
            if (organization.get("alias").asText().equals(ORGANIZATION)) {
                return organization.get("id").asText();
            }
        }
        throw new IllegalStateException("No organization " + ORGANIZATION);
    }

    private static List<String> texts(JsonNode array, String field) {
        List<String> texts = new ArrayList<>();
        if (array != null) {
            array.forEach(item -> texts.add(field == null ? item.asText() : item.get(field).asText()));
        }
        return texts;
    }
}
