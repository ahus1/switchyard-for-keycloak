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
        UserUpsert upsert = new UserUpsert("u1", "alice", "alice@example.org", true, "Alice", "Example", true, 1_600_000_000_000L,
                List.of("switchyard-user"), 1_700_000_100, "ldap-1", Map.of("department", List.of("a", "b")), List.of("VERIFY_EMAIL"),
                List.of(new CredentialSnapshot("c1", "password", "my password", 1_600_000_000_000L, "{\"value\":\"h\"}", "{\"hashIterations\":5}"),
                        new CredentialSnapshot("c2", "otp", null, 1_600_000_000_001L, "{\"value\":\"k\"}", "{\"digits\":6}")),
                List.of(new IdentityProviderLink("idp", "idp-user", "alice@idp", "{\"access_token\":\"t\"}")),
                Map.of("switchyard-app", List.of("viewer")), List.of("/staff/admins"),
                List.of(new OrganizationMembership("acme", OrganizationMembership.MANAGED)),
                List.of(new OrganizationGroupMembership("acme", "/engineering")),
                List.of(new ConsentSnapshot("consent-app", List.of("profile", "email"))),
                List.of(new VerifiableCredentialSnapshot("vc1", "scope-1", "r1", 1_600_000_000_000L, 1_600_000_000_002L, Map.of("email", List.of("a@b")))),
                List.of(new IssuedVerifiableCredentialSnapshot("ivc1", "vc1", "client-uuid", "r1", 1_600_000_000_003L, null)));
        SwitchyardBatch batch = new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "switchyard",
                1_700_000_000_000L, List.of("u1"), List.of("s1"), null, List.of(
                        upsert,
                        new SessionSync("s1", "u1", "alice", "10.0.0.1", "openid-connect", false, 1_700_000_000, 1_700_000_010,
                                Map.of("n", "v"), List.of(new ClientSessionSnapshot("switchyard-app", "https://app.example/callback", null,
                                        1_700_000_000, 1_700_000_010, Map.of("startedAt", "1700000000"))), true),
                        new SessionLogout("s1", "u1", true),
                        new SessionLogout("s1", null, false),
                        new UserLogout("u1"),
                        new UserSessions("u1", List.of("s1"), List.of()),
                        new GrantRevoke("u1", "switchyard-app", true),
                        new UserDelete("u1")),
                true, null);

        String json = mapper.writeValueAsString(batch);

        assertEquals(batch, mapper.readValue(json, SwitchyardBatch.class));
        assertEquals(List.of("USER_UPSERT", "SESSION_SYNC", "SESSION_LOGOUT", "SESSION_LOGOUT", "USER_LOGOUT", "USER_SESSIONS", "GRANT_REVOKE", "USER_DELETE"),
                mapper.readTree(json).get("items").valueStream().map(item -> item.get("type").asText()).toList());
    }

    @Test
    void roundTripOfAFederatedUserUpsertWithoutProviderFields() throws Exception {
        String user = "f:5f1e0c2a-7d3b-4c8e-9a61-2b4d8e0f7a13:fred";
        FederatedUserUpsert upsert = new FederatedUserUpsert(user, "5f1e0c2a-7d3b-4c8e-9a61-2b4d8e0f7a13", 1_700_000_100,
                Map.of("firstName", List.of("Fred")), List.of("CONFIGURE_TOTP"),
                List.of(new CredentialSnapshot("c1", "otp", null, 1_600_000_000_001L, "{\"value\":\"k\"}", "{\"digits\":6}")),
                List.of(new IdentityProviderLink("idp", "idp-user", "fred@idp", null)), List.of("switchyard-user"),
                Map.of("switchyard-app", List.of("viewer")), List.of("/staff"),
                List.of(new OrganizationMembership("acme", OrganizationMembership.UNMANAGED)),
                List.of(new OrganizationGroupMembership("acme", "/engineering")),
                List.of(new ConsentSnapshot("consent-app", List.of("profile"))),
                List.of(new VerifiableCredentialSnapshot("vc1", "scope-1", null, null, null, null)),
                List.of(new IssuedVerifiableCredentialSnapshot("ivc1", "vc1", "client-uuid", null, 1_600_000_000_003L, 1_600_000_100_000L)));
        SwitchyardBatch batch = new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "switchyard",
                1_700_000_000_000L, List.of(user), List.of(), null, List.of(upsert), null, null);

        String json = mapper.writeValueAsString(batch);

        assertEquals(batch, mapper.readValue(json, SwitchyardBatch.class));
        var item = mapper.readTree(json).get("items").get(0);
        assertEquals("FEDERATED_USER_UPSERT", item.get("type").asText());
        assertFalse(item.has("username") || item.has("email") || item.has("enabled") || item.has("createdTimestamp"), item.toString());
        BatchSummary summary = BatchSummary.of(batch.batchId(), "switchyard", batch.items());
        assertEquals(List.of("FEDERATED_USER_UPSERT " + user), summary.items());
        assertEquals("FEDERATED_USER_UPSERT=1", BatchSummary.itemCounts(batch.items()));
        assertEquals(List.of(user), summary.resync().users());
    }

    @Test
    void roundTripOfSingleUseItemsAndEnvelopeFields() throws Exception {
        SwitchyardBatch batch = new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.GREEN, "26.6.4", "switchyard",
                1_700_000_000_000L, List.of(), List.of(), List.of(SingleUseKeys.hash("k1"), SingleUseKeys.revokedTokenHash("t1")), List.of(
                        new SingleUsePut("k1", 1_700_000_060_000L, Map.of("n", "v")),
                        new SingleUsePut("k2", null, Map.of()),
                        new SingleUseRemove("k1"),
                        new TokenRevoke("t1", 1_700_000_060_000L)),
                null, true);

        String json = mapper.writeValueAsString(batch);

        assertEquals(batch, mapper.readValue(json, SwitchyardBatch.class));
        assertEquals(List.of("SINGLE_USE_PUT", "SINGLE_USE_PUT", "SINGLE_USE_REMOVE", "TOKEN_REVOKE"),
                mapper.readTree(json).get("items").valueStream().map(item -> item.get("type").asText()).toList());
        assertNull(mapper.readTree(json).get("items").get(1).get("expiresAt").numberValue(), "a replace has no expiry");
        batch.items().forEach(item -> assertNull(item.userId()));
    }

    @Test
    void roundTripOfStoredEventsWithUnknownTypesAsStrings() throws Exception {
        StoredEvent event = new StoredEvent(new StoredEvent.Event("e1", 1_700_000_000_000L, "LOGIN", "realm-id", "app", "u1", "s1", "10.0.0.1", null,
                Map.of("username", "alice")));
        StoredAdminEvent admin = new StoredAdminEvent(new StoredAdminEvent.Event("a1", 1_700_000_000_001L, "realm-id",
                new StoredAdminEvent.AuthDetails("master", "admin-cli", "admin1", "10.0.0.2"), "CREATE", "USER", "users/u1", "{\"username\":\"alice\"}",
                null, null));
        StoredEvent unknown = new StoredEvent(new StoredEvent.Event("e2", 2L, "FUTURE_EVENT", null, null, null, null, null, "boom", null));
        StoredAdminEvent unknownAdmin = new StoredAdminEvent(new StoredAdminEvent.Event("a2", 3L, null, null, "FUTURE_OPERATION", "FUTURE", null, null,
                null, null));
        SwitchyardBatch batch = new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "r", 1L, List.of(),
                null, null, List.of(event, admin, unknown, unknownAdmin), null, null);

        String json = mapper.writeValueAsString(batch);

        assertEquals(batch, mapper.readValue(json, SwitchyardBatch.class));
        assertEquals("LOGIN", mapper.readTree(json).get("items").get(0).get("event").get("type").asText());
        assertEquals("STORED_EVENT", mapper.readTree(json).get("items").get(0).get("type").asText());
        assertEquals("STORED_ADMIN_EVENT", mapper.readTree(json).get("items").get(1).get("type").asText());
        assertEquals("admin-cli", mapper.readTree(json).get("items").get(1).get("event").get("authDetails").get("clientId").asText());
        assertEquals("FUTURE_OPERATION", ((StoredAdminEvent) mapper.readValue(json, SwitchyardBatch.class).items().get(3)).event().operationType());
        batch.items().forEach(item -> assertNull(item.userId(), "the event's user is not the item's user"));
    }

    @Test
    void summaryAndResyncOfStoredEventsHaveNoDetailsAddressesOrRepresentations() throws Exception {
        List<SwitchyardPayload> items = List.of(
                new StoredEvent(new StoredEvent.Event("e1", 5L, "LOGIN", "r", "app", "u1", "s1", "10.1.2.3", null, Map.of("secret", "detail-value"))),
                new StoredEvent(new StoredEvent.Event("e1", 5L, "LOGIN", "r", "app", "u1", "s1", "10.1.2.3", null, null)),
                new StoredAdminEvent(new StoredAdminEvent.Event("a1", 6L, "r", new StoredAdminEvent.AuthDetails("master", "cli", "admin1", "10.4.5.6"),
                        "UPDATE", "USER", "users/u1", "{\"secret\":\"representation\"}", null, Map.of("k", "detail-value"))));

        BatchSummary summary = BatchSummary.of(UUID.randomUUID(), "r", items);

        assertEquals(List.of("STORED_EVENT e1 LOGIN at 5", "STORED_EVENT e1 LOGIN at 5", "STORED_ADMIN_EVENT a1 UPDATE at 6"), summary.items());
        assertEquals("STORED_EVENT=2,STORED_ADMIN_EVENT=1", BatchSummary.itemCounts(items));
        String body = mapper.writeValueAsString(summary.resync());
        assertEquals("{\"users\":[],\"sessions\":[],\"events\":[{\"id\":\"e1\",\"time\":5}],\"adminEvents\":[{\"id\":\"a1\",\"time\":6}]}", body);
        assertEquals(summary.resync(), mapper.readValue(body, ResyncRequest.class));
        String text = summary + mapper.writeValueAsString(summary) + body;
        assertFalse(text.contains("10.") || text.contains("detail-value") || text.contains("representation") || text.contains("admin1"), text);
    }

    @Test
    void resyncRequestWithoutEventsParses() throws Exception {
        ResyncRequest request = mapper.readValue("{\"users\":[\"u1\"],\"sessions\":[]}", ResyncRequest.class);

        assertNull(request.events());
        assertNull(request.adminEvents());
    }

    @Test
    void roundTripOfTheCaptureReport() throws Exception {
        CaptureReport report = new CaptureReport(ClusterName.GREEN, new CaptureRecord(CaptureState.RECORDING, 1_700_000_000_000L), true, 5L, 60_000);
        assertEquals(report, mapper.readValue(mapper.writeValueAsString(report), CaptureReport.class));
        CaptureReport unstored = new CaptureReport(ClusterName.BLUE, new CaptureRecord(CaptureState.SLEEPING, null), false, null, 60_000);
        String json = mapper.writeValueAsString(unstored);
        assertEquals(unstored, mapper.readValue(json, CaptureReport.class));
        assertEquals("{\"state\":\"SLEEPING\"}", mapper.writeValueAsString(unstored.record()), "no storedAt without a record");
    }

    @Test
    void hashOfARevokedTokenIsThatOfItsRevokedKey() {
        assertEquals(SingleUseKeys.hash("t1.revoked"), SingleUseKeys.revokedTokenHash("t1"));
        assertEquals("n4bQgYhMfWWaL-qgxVrQFaO_TxsrC4Is0V1sFbDwCgg", SingleUseKeys.hash("test"));
    }

    @Test
    void summaryHasHashesAndTokenIdsButNoKeysOrNotes() throws Exception {
        UUID id = UUID.randomUUID();
        List<SwitchyardPayload> items = List.of(new SingleUsePut("secret-key", 5L, Map.of("n", "secret-note")), new SingleUsePut("secret-key2", null, Map.of()),
                new SingleUseRemove("secret-key"), new TokenRevoke("t1", 7L), new UserLogout("u1"));

        BatchSummary summary = BatchSummary.of(id, "r", items);

        assertEquals(List.of("SINGLE_USE_PUT " + SingleUseKeys.hash("secret-key") + " expires 5", "SINGLE_USE_PUT " + SingleUseKeys.hash("secret-key2"),
                "SINGLE_USE_REMOVE " + SingleUseKeys.hash("secret-key"), "TOKEN_REVOKE t1 expires 7", "USER_LOGOUT u1"), summary.items());
        assertEquals(new ResyncRequest(List.of("u1"), List.of(), List.of(new ResyncRequest.RevokedToken("t1", 7L))), summary.resync());
        assertEquals("{\"users\":[\"u1\"],\"sessions\":[],\"revokedTokens\":[{\"id\":\"t1\",\"expiresAt\":7}]}",
                mapper.writeValueAsString(summary.resync()));
        String text = summary + mapper.writeValueAsString(summary) + items;
        assertFalse(text.contains("secret-"), text);
    }

    @Test
    void absentFieldsAndFlagsKeepTheirMeaning() throws Exception {
        String json = """
                {"schemaVersion":2,"batchId":"6f1c2b7e-0a7d-4a43-9d1e-2b1f6f0d9a11","sourceCluster":"BLUE","realm":"r","createdAt":1,
                 "userIds":["u1"],
                 "items":[{"type":"USER_UPSERT","userId":"u1","username":"alice","realmRoles":["r1"]},
                          {"type":"SESSION_SYNC","sessionId":"s1","userId":"u1","started":1,"clientSessions":[]},
                          {"type":"SESSION_LOGOUT","sessionId":"s1","userId":"u1"}]}""";

        SwitchyardBatch batch = mapper.readValue(json, SwitchyardBatch.class);

        assertNull(batch.sourceVersion(), "malformed, which the proxy and the SPI reject");
        assertNull(batch.sessionIds(), "an absent list, which means none");
        assertNull(batch.singleUseKeys(), "an absent list, which means none");
        assertNull(batch.resync(), "an absent flag, which means captured from events");
        assertNull(batch.unguarded(), "an absent flag, which means guarded");
        UserUpsert upsert = (UserUpsert) batch.items().get(0);
        assertNull(upsert.credentials());
        assertNull(upsert.groups(), "an absent field is not managed by the item");
        assertNull(((SessionSync) batch.items().get(1)).offline(), "an online session");
        assertEquals(new SessionLogout("s1", "u1"), batch.items().get(2));
        assertNull(((SessionLogout) batch.items().get(2)).offline(), "an online session");
    }

    @Test
    void absentFieldsStayNull() throws Exception {
        UserUpsert upsert = (UserUpsert) mapper.readValue("{\"type\":\"USER_UPSERT\",\"userId\":\"u1\"}", SwitchyardPayload.class);

        assertEquals(new UserUpsert("u1", null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null), upsert);
    }

    @Test
    void unknownFieldsAreIgnored() throws Exception {
        String json = """
                {"schemaVersion":2,"batchId":"6f1c2b7e-0a7d-4a43-9d1e-2b1f6f0d9a11","sourceCluster":"GREEN","sourceVersion":"26.8.2","realm":"r","createdAt":1,
                 "future":{"x":1},"userIds":["u1"],
                 "items":[{"type":"SESSION_LOGOUT","sessionId":"s1","userId":"u1","future":true},
                          {"type":"SESSION_SYNC","sessionId":"s1","userId":"u1","clientSessions":[{"clientId":"c","future":1}]},
                          {"type":"USER_UPSERT","userId":"u1","credentials":[{"id":"c1","future":1}]}]}""";

        SwitchyardBatch batch = mapper.readValue(json, SwitchyardBatch.class);

        assertEquals(ClusterName.GREEN, batch.sourceCluster());
        assertInstanceOf(SessionLogout.class, batch.items().get(0));
        assertEquals("c", ((SessionSync) batch.items().get(1)).clientSessions().get(0).clientId());
        assertEquals("c1", ((UserUpsert) batch.items().get(2)).credentials().get(0).id());
    }

    @Test
    void unknownTypeFailsTheBatch() {
        String json = """
                {"schemaVersion":2,"batchId":"6f1c2b7e-0a7d-4a43-9d1e-2b1f6f0d9a11","sourceCluster":"BLUE","sourceVersion":"26.6.4","realm":"r","createdAt":1,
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
        CredentialSnapshot credential = new CredentialSnapshot("c2", "otp", "phone", 1L, "{\"value\":\"secret-seed\"}", "{}");
        IdentityProviderLink link = new IdentityProviderLink("idp", "idp-user", "alice", "{\"access_token\":\"secret-token\"}");
        UserUpsert upsert = new UserUpsert("u1", null, null, null, null, null, null, null, null, null, null, null, null, List.of(credential),
                List.of(link), null, null, null, null, null, null, null);

        assertFalse(upsert.toString().contains("secret-"), upsert.toString());
    }
}
