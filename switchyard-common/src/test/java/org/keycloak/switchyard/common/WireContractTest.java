// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.InvalidTypeIdException;
import org.junit.jupiter.api.Test;

class WireContractTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void roundTripOfEveryItemTypeAndField() throws Exception {
        UserUpsert upsert = new UserUpsert("u1", "alice", "alice@example.org", true, "Alice", "Example", true, 1_600_000_000_000L, null,
                List.of("switchyard-user"), 1_700_000_100, "ldap-1", Map.of("department", List.of("a", "b")), List.of("VERIFY_EMAIL"),
                List.of(new CredentialSnapshot("c1", "password", "my password", 1_600_000_000_000L, "{\"value\":\"h\"}", "{\"hashIterations\":5}"),
                        new CredentialSnapshot("c2", "otp", null, 1_600_000_000_001L, "{\"value\":\"k\"}", "{\"digits\":6}")),
                List.of(new IdentityProviderLink("idp", "idp-user", "alice@idp", "{\"access_token\":\"t\"}")),
                Map.of("switchyard-app", List.of("viewer")), List.of("/staff/admins"),
                List.of(new OrganizationMembership("acme", OrganizationMembership.MANAGED)),
                List.of(new OrganizationGroupMembership("acme", "/engineering")),
                List.of(new ConsentSnapshot("consent-app", List.of("profile", "email"))));
        SwitchyardBatch batch = new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "switchyard",
                1_700_000_000_000L, List.of("u1"), List.of("s1"), List.of(
                        upsert,
                        new SessionSync("s1", "u1", "alice", "10.0.0.1", "openid-connect", false, 1_700_000_000, 1_700_000_010,
                                Map.of("n", "v"), List.of(new ClientSessionSnapshot("switchyard-app", "https://app.example/callback", null,
                                        1_700_000_000, 1_700_000_010, Map.of("startedAt", "1700000000"))), true),
                        new SessionLogout("s1", "u1", true),
                        new SessionLogout("s1", null, false),
                        new UserLogout("u1"),
                        new GrantRevoke("u1", "switchyard-app", true),
                        new UserDelete("u1")),
                true);

        String json = mapper.writeValueAsString(batch);

        assertEquals(batch, mapper.readValue(json, SwitchyardBatch.class));
        assertEquals(List.of("USER_UPSERT", "SESSION_SYNC", "SESSION_LOGOUT", "SESSION_LOGOUT", "USER_LOGOUT", "GRANT_REVOKE", "USER_DELETE"),
                mapper.readTree(json).get("items").valueStream().map(item -> item.get("type").asText()).toList());
    }

    @Test
    void milestoneOneBatchKeepsItsMeaning() throws Exception {
        String json = """
                {"schemaVersion":1,"batchId":"6f1c2b7e-0a7d-4a43-9d1e-2b1f6f0d9a11","sourceCluster":"BLUE","realm":"r","createdAt":1,
                 "userIds":["u1"],
                 "items":[{"type":"USER_UPSERT","userId":"u1","username":"alice","realmRoles":["r1"],
                           "password":{"id":"c1","type":"password","createdDate":1,"secretData":"{}","credentialData":"{}"}},
                          {"type":"SESSION_SYNC","sessionId":"s1","userId":"u1","started":1,"clientSessions":[]},
                          {"type":"SESSION_LOGOUT","sessionId":"s1","userId":"u1"}]}""";

        SwitchyardBatch batch = mapper.readValue(json, SwitchyardBatch.class);

        assertNull(batch.sessionIds(), "an absent list, which means none");
        assertNull(batch.resync(), "an absent flag, which means captured from events");
        UserUpsert upsert = (UserUpsert) batch.items().get(0);
        assertEquals("c1", upsert.password().id(), "the target reads password when credentials is absent (D-19)");
        assertNull(upsert.credentials());
        assertNull(upsert.groups(), "an absent field is not managed by the item");
        assertNull(((SessionSync) batch.items().get(1)).offline(), "an online session");
        assertEquals(new SessionLogout("s1", "u1"), batch.items().get(2));
        assertNull(((SessionLogout) batch.items().get(2)).offline(), "an online session");
    }

    @Test
    void absentFieldsStayNull() throws Exception {
        UserUpsert upsert = (UserUpsert) mapper.readValue("{\"type\":\"USER_UPSERT\",\"userId\":\"u1\"}", SwitchyardPayload.class);

        assertEquals(new UserUpsert("u1", null, null, null, null, null, null, null, null, null), upsert);
    }

    @Test
    void unknownFieldsAreIgnored() throws Exception {
        String json = """
                {"schemaVersion":1,"batchId":"6f1c2b7e-0a7d-4a43-9d1e-2b1f6f0d9a11","sourceCluster":"GREEN","realm":"r","createdAt":1,
                 "future":{"x":1},"userIds":["u1"],
                 "items":[{"type":"SESSION_LOGOUT","sessionId":"s1","userId":"u1","future":true},
                          {"type":"SESSION_SYNC","sessionId":"s1","userId":"u1","clientSessions":[{"clientId":"c","future":1}]},
                          {"type":"USER_UPSERT","userId":"u1","password":{"id":"c1","future":1}}]}""";

        SwitchyardBatch batch = mapper.readValue(json, SwitchyardBatch.class);

        assertEquals(ClusterName.GREEN, batch.sourceCluster());
        assertInstanceOf(SessionLogout.class, batch.items().get(0));
        assertEquals("c", ((SessionSync) batch.items().get(1)).clientSessions().get(0).clientId());
        assertEquals("c1", ((UserUpsert) batch.items().get(2)).password().id());
    }

    @Test
    void unknownTypeFailsTheBatch() {
        String json = """
                {"schemaVersion":1,"batchId":"6f1c2b7e-0a7d-4a43-9d1e-2b1f6f0d9a11","sourceCluster":"BLUE","realm":"r","createdAt":1,
                 "userIds":["u1"],"items":[{"type":"SESSION_LOGOUT","sessionId":"s1","userId":"u1"},{"type":"USER_MERGE","userId":"u1"}]}""";

        assertThrows(InvalidTypeIdException.class, () -> mapper.readValue(json, SwitchyardBatch.class));
    }

    @Test
    void ingestResponseUsesLowerCaseOutcome() throws Exception {
        String json = mapper.writeValueAsString(new IngestResponse(42, DeliveryOutcome.QUEUED));

        assertEquals("{\"seqId\":42,\"outcome\":\"queued\"}", json);
        assertEquals(new IngestResponse(42, DeliveryOutcome.QUEUED), mapper.readValue(json, IngestResponse.class));
    }

    @Test
    void credentialMaterialIsNotInToString() {
        PasswordCredential password = new PasswordCredential("c1", "password", 1L, "{\"value\":\"secret-hash\"}", "{}");
        CredentialSnapshot credential = new CredentialSnapshot("c2", "otp", "phone", 1L, "{\"value\":\"secret-seed\"}", "{}");
        IdentityProviderLink link = new IdentityProviderLink("idp", "idp-user", "alice", "{\"access_token\":\"secret-token\"}");
        UserUpsert upsert = new UserUpsert("u1", null, null, null, null, null, null, null, password, null, null, null, null, null, List.of(credential),
                List.of(link), null, null, null, null, null);

        assertFalse(upsert.toString().contains("secret-"), upsert.toString());
    }
}
