// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitNoBacklog;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/**
 * Keycloak's LDAP federation with one OpenLDAP directory that both clusters share (D-120, A-48, A-51).
 * <p>
 * It runs in the shared environment with the realm {@code switchyard-ldap} and its own directory users, and leaves the proxy in mode {@code BLUE}.
 */
class LdapIT {

    private static final String PATH = "/" + SwitchyardEnvironment.LDAP_REALM;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    private static SwitchyardEnvironment environment;

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    /**
     * A user without import and edit mode {@code WRITABLE}: the OTP credential set up on {@code BLUE} works on {@code GREEN}, the password changed on
     * {@code GREEN} goes to the directory and works on {@code BLUE} after the rollback, and the removal on {@code BLUE} deletes the user from the
     * directory and leaves {@code GREEN} none of its local data.
     * Keycloak's LDAP provider refuses role mappings, required actions and unmapped attributes for such a user, so the user sets up OTP and changes
     * the password with application-initiated actions.
     */
    @Test
    void userWithoutImportKeepsItsLocalDataAcrossASwitchAndARollback() {
        ProxyNode proxy = environment.proxy();
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        String username = SwitchyardEnvironment.LDAP_WITHOUT_IMPORT_USERS.getFirst();
        String password = environment.secrets().userPassword();
        String clientSecret = environment.secrets().clientSecret();
        String userId = userId(blue, username);
        assertTrue(userId.startsWith("f:" + SwitchyardEnvironment.LDAP_WITHOUT_IMPORT_ID + ":"), "a user without import: " + userId);
        String path = PATH + "/users/" + userId;

        Set<Long> usedPeriods = new HashSet<>(List.of(Browser.period(System.currentTimeMillis())));
        Browser setUp = browser().kcAction("CONFIGURE_TOTP");
        setUp.login(username, password, clientSecret);
        usedPeriods.add(Browser.period(System.currentTimeMillis()));
        String secret = setUp.otpSecret();
        assertNotNull(secret, "the OTP set up on BLUE");
        awaitNoBacklog();
        List<String> otp = credentialIds(blue, userId, "otp");
        assertEquals(1, otp.size(), "the OTP credential on BLUE");
        assertEquals(otp, credentialIds(green, userId, "otp"), "the OTP credential on GREEN");

        String newPassword = "Changed-" + UUID.randomUUID();
        String sid;
        try {
            proxy.cutover("DRAINING_TO_GREEN");
            proxy.cutover("GREEN");
            JsonNode onGreen = browser().kcAction("UPDATE_PASSWORD").otpCode(Browser.unusedTotp(secret, usedPeriods)).newPassword(newPassword)
                    .login(username, password, clientSecret);
            assertEquals(userId, Browser.claims(onGreen.get("access_token").asText()).get("sub").asText());
            awaitNoBacklog();
            for (KeycloakNode node : List.of(blue, green)) {
                assertTrue(credentialIds(node, userId, "password").isEmpty(), "the new password is in the directory, not in federated storage of " + node.name());
            }

            proxy.cutover("DRAINING_TO_BLUE");
            proxy.cutover("BLUE");
            assertThrows(IllegalStateException.class, () -> browser().login(username, password, clientSecret), "the old password on BLUE");
            JsonNode onBlue = browser().otpCode(Browser.unusedTotp(secret, usedPeriods)).login(username, newPassword, clientSecret);
            sid = Browser.claims(onBlue.get("refresh_token").asText()).get("sid").asText();
        } finally {
            restoreBlue();
        }
        assertNotNull(session(green, userId, sid), "the session of BLUE on GREEN");
        assertTrue(localData(userId) > 0, "the local data on GREEN");

        blue.admin().delete(path);
        assertFalse(environment.inDirectory(username), "BLUE's removal deletes the user from the directory");
        awaitNoBacklog();
        // a call of LDAP's removal on GREEN would fail for the deleted entry, and the batch would not drain
        assertEquals(0, localData(userId), "GREEN holds none of the user's local data");
        assertEquals(404, green.admin().send("GET", path, "").statusCode(), "the user on GREEN");
    }

    /**
     * A-51: a first login of a user of the component with import, on {@code BLUE} and after the switch on {@code GREEN}, queues one batch with the
     * user's {@code USER_UPSERT} before its {@code SESSION_SYNC}, which the other cluster applies.
     */
    @Test
    void firstLoginImportsTheUserBeforeItsSessionOnBothVersions() {
        ProxyNode proxy = environment.proxy();
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        firstLogin(blue, green, SwitchyardEnvironment.LDAP_WITH_IMPORT_USERS.get(0));
        try {
            proxy.cutover("DRAINING_TO_GREEN");
            proxy.cutover("GREEN");
            firstLogin(green, blue, SwitchyardEnvironment.LDAP_WITH_IMPORT_USERS.get(1));
        } finally {
            restoreBlue();
        }
    }

    private static void firstLogin(KeycloakNode source, KeycloakNode target, String username) {
        JsonNode tokens = browser().login(username, environment.secrets().userPassword(), environment.secrets().clientSecret());
        String userId = Browser.claims(tokens.get("access_token").asText()).get("sub").asText();
        String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
        assertFalse(userId.startsWith("f:"), "an imported user: " + userId);
        // the online form of the session, followed by the next item or the end of the list
        Pattern online = Pattern.compile("SESSION_SYNC " + Pattern.quote(sid) + "[,\\]]");
        String batch = source.logs().lines().filter(line -> line.contains("Dispatched batch") && online.matcher(line).find())
                .findFirst().orElseThrow(() -> new AssertionError("no batch with the session " + sid + " on " + source.name()));
        int user = batch.indexOf("USER_UPSERT " + userId);
        assertTrue(user >= 0 && user < batch.indexOf("SESSION_SYNC " + sid), "the user before its session on " + source.name() + ": " + batch);
        awaitNoBacklog();
        assertEquals(SwitchyardEnvironment.LDAP_WITH_IMPORT_ID, target.admin().get(PATH + "/users/" + userId).path("federationLink").asText(),
                "the imported user on " + target.name());
        assertNotNull(session(target, userId, sid), "the session on " + target.name());
    }

    private static Browser browser() {
        return new Browser(environment.proxy().publicUrl(), environment.proxy().publicUrl()).realm(SwitchyardEnvironment.LDAP_REALM);
    }

    private static String userId(KeycloakNode node, String username) {
        return node.admin().get(PATH + "/users?exact=true&username=" + username).get(0).get("id").asText();
    }

    // The IDs of the user's stored credentials of a type; the admin API lists the directory's password without an ID.
    private static List<String> credentialIds(KeycloakNode node, String userId, String type) {
        List<String> ids = new ArrayList<>();
        node.admin().get(PATH + "/users/" + userId + "/credentials").forEach(credential -> {
            if (credential.get("type").asText().equals(type) && credential.hasNonNull("id")) {
                ids.add(credential.get("id").asText());
            }
        });
        return ids;
    }

    private static JsonNode session(KeycloakNode node, String userId, String sid) {
        for (JsonNode session : node.admin().get(PATH + "/users/" + userId + "/sessions")) {
            if (session.get("id").asText().equals(sid)) {
                return session;
            }
        }
        return null;
    }

    // The rows of GREEN that hold the user's federated storage and sessions.
    private static int localData(String userId) {
        String id = "'" + userId + "'";
        String count = environment.queryGreenDatabase(String.join(" + ",
                "SELECT (SELECT count(*) FROM fed_user_credential WHERE user_id = " + id + ")",
                "(SELECT count(*) FROM fed_user_role_mapping WHERE user_id = " + id + ")",
                "(SELECT count(*) FROM fed_user_required_action WHERE user_id = " + id + ")",
                "(SELECT count(*) FROM fed_user_attribute WHERE user_id = " + id + ")",
                "(SELECT count(*) FROM offline_user_session WHERE user_id = " + id + ")"));
        return Integer.parseInt(count.trim());
    }

    private static void restoreBlue() {
        ProxyNode proxy = environment.proxy();
        awaitNoBacklog();
        String mode = proxy.status().get("mode").asText();
        if (mode.equals("GREEN")) {
            proxy.cutover("DRAINING_TO_BLUE");
        }
        if (!mode.equals("BLUE")) {
            proxy.cutover("BLUE");
        }
    }
}
