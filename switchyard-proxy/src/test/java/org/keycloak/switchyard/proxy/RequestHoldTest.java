// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.SingleUseKeys;

class RequestHoldTest {

    private static String jwt(String payload) {
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        return encoder.encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8)) + "."
                + encoder.encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".sig";
    }

    @Test
    void adminPathsNameTheUserBelowUsers() {
        for (String path : new String[] {
                "/admin/realms/r/users/U1",
                "/admin/realms/r/users/U1/credentials/c",
                "/admin/realms/r/ui-ext/effective-roles/users/U1",
                "/admin/realms/r/ui-ext/available-roles/users/U1",
                "/admin/realms/r/ui-ext/role-mapping-delete/users/U1",
                "/admin/realms/r/attack-detection/brute-force/users/U1",
                "/admin/realms/r/ext/users/U1/",
                "//admin/./realms/r/x/../users/U1;m=1",
                "/admin/realms/r/users/%55%31",
                "/admin/realms/r%2Fusers%2FU1"}) {
            assertEquals(Set.of("u:U1"), RequestHold.adminKeys(path), path);
        }
    }

    @Test
    void adminPathsNameEachUserOfSeveralPairs() {
        assertEquals(Set.of("u:A", "u:B"), RequestHold.adminKeys("/admin/realms/r/users/A/x/users/B"));
    }

    @Test
    void sessionsPathNamesTheSession() {
        assertEquals(Set.of("s:S1"), RequestHold.adminKeys("/admin/realms/r/sessions/S1"));
        assertEquals(Set.of("s:S1"), RequestHold.adminKeys("/admin/realms/r/sessions%2FS1"));
    }

    @Test
    void scimPathNamesTheUser() {
        assertEquals(Set.of("u:U1"), RequestHold.adminKeys("/realms/r/scim/v2/Users/U1"));
        assertEquals(Set.of("u:U1"), RequestHold.adminKeys("/realms/r/scim/v2/Users%2FU1"));
        assertEquals(Set.of(), RequestHold.adminKeys("/realms/r/scim/v2/Users"));
    }

    @Test
    void otherPathsNameNothing() {
        for (String path : new String[] {
                "/admin/realms/r/clients/x", "/admin/realms/r/users", "/admin/realms/r/users/", "/admin/realms/r",
                "/admin/api/r/users/U1", "/realms/r/users/U1", "/realms/r/protocol/openid-connect/token", "/admin/realms/r/users/%zz"}) {
            assertEquals(Set.of(), RequestHold.adminKeys(path), path);
        }
    }

    @Test
    void aSegmentAfterUsersThatIsNoIdMakesAHarmlessKey() {
        assertEquals(Set.of("u:count"), RequestHold.adminKeys("/admin/realms/r/users/count"));
    }

    @Test
    void bearerJwtNamesItsSubjectAndSession() {
        String token = jwt("{\"sub\":\"U1\",\"sid\":\"S1\"}");
        assertEquals(Set.of("u:U1", "s:S1"), RequestHold.bearerKeys("Bearer " + token));
        assertEquals(Set.of("u:U1", "s:S1"), RequestHold.bearerKeys("bEaReR " + token));
    }

    @Test
    void otherBearerTokensNameNothing() {
        String payload = jwt("{\"sub\":\"U1\"}").split("\\.")[1];
        String oversized = "Bearer " + jwt("{\"sub\":\"U1\",\"pad\":\"" + "x".repeat(BearerCaller.MAX_HEADER_CHARS) + "\"}");
        for (String header : new String[] {
                null, "Basic " + jwt("{\"sub\":\"U1\"}"), "Bearer a." + payload + ".b.c.d", "Bearer opaque-token",
                "Bearer a.!!!.c", "Bearer a." + Base64.getUrlEncoder().encodeToString("[]".getBytes(StandardCharsets.UTF_8)) + ".c",
                oversized}) {
            assertEquals(Set.of(), RequestHold.bearerKeys(header), String.valueOf(header));
        }
    }

    @Test
    void deviceCodeNamesItsSingleUseKey() {
        assertEquals(Set.of("k:" + SingleUseKeys.hash("dc.abc")),
                RequestHold.formKeys("grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Adevice_code&device_code=abc", "r"));
    }

    @Test
    void cibaNamesItsRealm() {
        assertEquals(Set.of("r:my realm"),
                RequestHold.formKeys("grant_type=urn%3Aopenid%3Aparams%3Agrant-type%3Aciba&auth_req_id=x", RequestHold.realmOf("/realms/my%20realm/protocol/openid-connect/token")));
    }

    @Test
    void otherGrantsNameNoDeviceOrRealmKey() {
        for (String form : new String[] {"grant_type=authorization_code&code=c", "grant_type=refresh_token", "grant_type=client_credentials"}) {
            assertEquals(Set.of(), RequestHold.formKeys(form, "r"), form);
        }
    }
}
