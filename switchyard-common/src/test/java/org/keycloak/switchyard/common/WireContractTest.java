// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.InvalidTypeIdException;
import org.junit.jupiter.api.Test;

class WireContractTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private static final byte[] NONCE = java.util.Base64.getDecoder().decode("AAECAwQFBgcICQoL");
    private static final byte[] BODY = java.util.Base64.getDecoder().decode("b3BhcXVl");

    /** A batch whose items carry the payloads' types and clear fields with a placeholder body, as the proxy sees them. */
    private static SwitchyardBatch batch(UUID batchId, ClusterName source, String realm, List<String> userIds, List<String> sessionIds,
            List<String> singleUseKeys, List<SwitchyardPayload> payloads, Boolean unguarded) {
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, batchId, source, "26.6.4", "0123456789abcdef", realm, 1_700_000_000_000L, userIds,
                sessionIds, singleUseKeys, items(payloads), unguarded, null, null);
    }

    private static List<SwitchyardItem> items(List<SwitchyardPayload> payloads) {
        return payloads.stream().map(payload -> SwitchyardItem.of(payload, NONCE, BODY, null, null)).toList();
    }

    /** Each payload survives its body's JSON, and the batch survives its own with the items' types, clear fields, nonces and bodies. */
    private void assertRoundTrip(SwitchyardBatch batch, List<SwitchyardPayload> payloads) throws Exception {
        for (SwitchyardPayload payload : payloads) {
            String body = mapper.writerFor(SwitchyardPayload.class).writeValueAsString(payload);
            assertEquals(payload, mapper.readValue(body, SwitchyardPayload.class));
            assertEquals(SwitchyardItem.typeOf(payload), mapper.readTree(body).get("type").asText());
        }
        assertEquals(batch, mapper.readValue(mapper.writeValueAsString(batch), SwitchyardBatch.class));
    }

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
        List<SwitchyardPayload> payloads = List.of(
                        upsert,
                        new SessionSync("s1", "u1", "alice", "10.0.0.1", "openid-connect", false, 1_700_000_000, 1_700_000_010,
                                "LOGGED_IN", Map.of("n", "v"), List.of(new ClientSessionSnapshot("switchyard-app", "https://app.example/callback", null,
                                        1_700_000_000, 1_700_000_010, Map.of("startedAt", "1700000000"))), true),
                        new SessionLogout("s1", "u1", true),
                        new SessionLogout("s1", null, false),
                        new UserLogout("u1"),
                        new UserSessions("u1", List.of("s1"), List.of()),
                        new GrantRevoke("u1", "switchyard-app", true),
                        new UserDelete("u1"));
        SwitchyardBatch batch = batch(UUID.randomUUID(), ClusterName.BLUE, "switchyard", List.of("u1"), List.of("s1"), null, payloads, null);

        assertRoundTrip(batch, payloads);
        String json = mapper.writeValueAsString(batch);
        assertEquals(List.of("USER_UPSERT", "SESSION_SYNC", "SESSION_LOGOUT", "SESSION_LOGOUT", "USER_LOGOUT", "USER_SESSIONS", "GRANT_REVOKE", "USER_DELETE"),
                mapper.readTree(json).get("items").valueStream().map(item -> item.get("type").asText()).toList());
        assertEquals("0123456789abcdef", mapper.readTree(json).get("keyId").asText());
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
        SwitchyardBatch batch = batch(UUID.randomUUID(), ClusterName.BLUE, "switchyard", List.of(user), List.of(), null, List.of(upsert), null);

        assertRoundTrip(batch, List.of(upsert));
        var item = mapper.readTree(mapper.writerFor(SwitchyardPayload.class).writeValueAsString(upsert));
        assertEquals("FEDERATED_USER_UPSERT", item.get("type").asText());
        assertFalse(item.has("username") || item.has("email") || item.has("enabled") || item.has("createdTimestamp"), item.toString());
        BatchSummary summary = BatchSummary.of(batch.batchId(), "switchyard", batch.items());
        assertEquals(List.of("FEDERATED_USER_UPSERT " + user), summary.items());
        assertEquals("FEDERATED_USER_UPSERT=1", BatchSummary.itemCounts(batch.items()));
        assertEquals(List.of(user), summary.users());
    }

    @Test
    void roundTripOfSingleUseItemsAndEnvelopeFields() throws Exception {
        List<SwitchyardPayload> payloads = List.of(
                        new SingleUsePut("k1", 1_700_000_060_000L, Map.of("n", "v")),
                        new SingleUsePut("k2", null, Map.of()),
                        new SingleUseRemove("k1"),
                        new TokenRevoke("t1", 1_700_000_060_000L));
        SwitchyardBatch batch = batch(UUID.randomUUID(), ClusterName.GREEN, "switchyard", List.of(), List.of(),
                List.of(SingleUseKeys.hash("k1"), SingleUseKeys.revokedTokenHash("t1")), payloads, true);

        assertRoundTrip(batch, payloads);
        String json = mapper.writeValueAsString(batch);
        assertEquals(List.of("SINGLE_USE_PUT", "SINGLE_USE_PUT", "SINGLE_USE_REMOVE", "TOKEN_REVOKE"),
                mapper.readTree(json).get("items").valueStream().map(item -> item.get("type").asText()).toList());
        assertNull(mapper.readTree(mapper.writerFor(SwitchyardPayload.class).writeValueAsString(payloads.get(1))).get("expiresAt").numberValue(),
                "a replace has no expiry");
        assertFalse(json.contains("\"k1\"") || json.contains("\"k2\""), "the clear fields carry the keys' hashes only: " + json);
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
        List<SwitchyardPayload> payloads = List.of(event, admin, unknown, unknownAdmin);
        SwitchyardBatch batch = batch(UUID.randomUUID(), ClusterName.BLUE, "r", List.of(), null, null, payloads, null);

        assertRoundTrip(batch, payloads);
        String json = mapper.writerFor(SwitchyardPayload.class).writeValueAsString(admin);
        assertEquals("admin-cli", mapper.readTree(json).get("event").get("authDetails").get("clientId").asText());
        assertEquals(List.of("LOGIN", "CREATE", "FUTURE_EVENT", "FUTURE_OPERATION"), batch.items().stream().map(item -> item.clear().eventType()).toList());
        batch.items().forEach(item -> assertNull(item.userId(), "the event's user is not the item's user"));
    }

    @Test
    void summaryOfStoredEventsHasNoDetailsAddressesOrRepresentations() throws Exception {
        List<SwitchyardPayload> items = List.of(
                new StoredEvent(new StoredEvent.Event("e1", 5L, "LOGIN", "r", "app", "u1", "s1", "10.1.2.3", null, Map.of("secret", "detail-value"))),
                new StoredEvent(new StoredEvent.Event("e1", 5L, "LOGIN", "r", "app", "u1", "s1", "10.1.2.3", null, null)),
                new StoredAdminEvent(new StoredAdminEvent.Event("a1", 6L, "r", new StoredAdminEvent.AuthDetails("master", "cli", "admin1", "10.4.5.6"),
                        "UPDATE", "USER", "users/u1", "{\"secret\":\"representation\"}", null, Map.of("k", "detail-value"))));

        BatchSummary summary = BatchSummary.of(UUID.randomUUID(), "r", items(items));

        assertEquals(List.of("STORED_EVENT e1 LOGIN at 5", "STORED_EVENT e1 LOGIN at 5", "STORED_ADMIN_EVENT a1 UPDATE at 6"), summary.items());
        assertEquals("STORED_EVENT=2,STORED_ADMIN_EVENT=1", BatchSummary.itemCounts(items(items)));
        String text = summary + mapper.writeValueAsString(summary) + mapper.writeValueAsString(items(items));
        assertFalse(text.contains("10.") || text.contains("detail-value") || text.contains("representation") || text.contains("admin1"), text);
    }

    @Test
    void summaryNamesTheUsersSessionsAndOutboxEntriesOfItsItems() {
        UUID group = UUID.randomUUID();
        List<SwitchyardItem> items = List.of(
                SwitchyardItem.of(new UserLogout("u1"), NONCE, BODY, "o1", group),
                SwitchyardItem.of(new SessionLogout("s1", "u2", false), NONCE, BODY, "o2", group),
                SwitchyardItem.of(new UserLogout("u1"), NONCE, BODY, "o3", group));

        BatchSummary summary = BatchSummary.of(UUID.randomUUID(), "r", items);

        assertEquals(List.of("u1", "u2"), summary.users());
        assertEquals(List.of("s1"), summary.sessions());
        assertEquals(List.of("o1", "o2", "o3"), summary.entries());
    }

    @Test
    void resyncRequestWithoutEventsParses() throws Exception {
        ResyncRequest request = mapper.readValue("{\"users\":[\"u1\"],\"sessions\":[]}", ResyncRequest.class);

        assertNull(request.events());
        assertNull(request.adminEvents());
    }

    @Test
    void roundTripOfTheCaptureReport() throws Exception {
        CaptureReport report = new CaptureReport(ClusterName.GREEN, new CaptureRecord(CaptureState.RECORDING, 1_700_000_000_000L, null, null, null, null, null), true, 5L, 60_000);
        assertEquals(report, mapper.readValue(mapper.writeValueAsString(report), CaptureReport.class));
        CaptureReport unstored = new CaptureReport(ClusterName.BLUE, new CaptureRecord(CaptureState.SLEEPING, null, null, null, null, null, null), false, null, 60_000);
        String json = mapper.writeValueAsString(unstored);
        assertEquals(unstored, mapper.readValue(json, CaptureReport.class));
        assertEquals("{\"state\":\"SLEEPING\",\"route\":\"proxy\"}", mapper.writeValueAsString(unstored.record()), "no storedAt without a record");
        assertFalse(json.contains("outbox"), "no outbox without its counts");
        CaptureReport counted = new CaptureReport(ClusterName.GREEN, report.record(), true, 5L, 60_000,
                new OutboxSummary(2, 1, 1_700_000_000_000L, 1_700_000_001_000L, null, new OutboxSummary.Crossings(3, 1_700_000_002_000L, 4, 5)));
        assertEquals(counted, mapper.readValue(mapper.writeValueAsString(counted), CaptureReport.class));
        assertNull(mapper.readValue("{\"pending\":2,\"deadLetters\":1,\"oldestCreatedAt\":5}", OutboxSummary.class).oldestPendingCreatedAt());
        assertEquals(OutboxSummary.Crossings.NONE, mapper.readValue("{\"pending\":2}", OutboxSummary.class).crossings());
    }

    @Test
    void captureRecordWithoutARouteDefaultsToTheProxy() throws Exception {
        CaptureRecord record = mapper.readValue("{\"state\":\"RECORDING\",\"storedAt\":7}", CaptureRecord.class);

        assertEquals(CaptureRoute.PROXY, record.route());
        assertEquals("{\"state\":\"RECORDING\",\"storedAt\":7,\"route\":\"proxy\"}", mapper.writeValueAsString(record));
        assertEquals(CaptureRoute.DIRECT, mapper.readValue("{\"state\":\"RECORDING\",\"storedAt\":7,\"route\":\"direct\"}", CaptureRecord.class).route());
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

        BatchSummary summary = BatchSummary.of(id, "r", items(items));

        assertEquals(List.of("SINGLE_USE_PUT " + SingleUseKeys.hash("secret-key") + " expires 5", "SINGLE_USE_PUT " + SingleUseKeys.hash("secret-key2"),
                "SINGLE_USE_REMOVE " + SingleUseKeys.hash("secret-key"), "TOKEN_REVOKE t1 expires 7", "USER_LOGOUT u1"), summary.items());
        assertEquals(List.of("u1"), summary.users());
        String text = summary + mapper.writeValueAsString(summary) + mapper.writeValueAsString(items(items));
        assertFalse(text.contains("secret-"), text);
    }

    @Test
    void absentFieldsAndFlagsKeepTheirMeaning() throws Exception {
        String json = """
                {"schemaVersion":3,"batchId":"6f1c2b7e-0a7d-4a43-9d1e-2b1f6f0d9a11","sourceCluster":"BLUE","realm":"r","createdAt":1,
                 "userIds":["u1"],
                 "items":[{"type":"SESSION_SYNC","clear":{"sessionId":"s1","userId":"u1"},"nonce":"bg==","body":"Yg=="}]}""";

        SwitchyardBatch batch = mapper.readValue(json, SwitchyardBatch.class);

        assertNull(batch.sourceVersion(), "malformed, which the proxy and the SPI reject");
        assertNull(batch.keyId(), "malformed, which the SPI rejects");
        assertNull(batch.sessionIds(), "an absent list, which means none");
        assertNull(batch.singleUseKeys(), "an absent list, which means none");
        assertNull(batch.unguarded(), "an absent flag, which means guarded");
        assertNull(batch.items().get(0).clear().offline(), "an online session");
        UserUpsert upsert = (UserUpsert) mapper.readValue("{\"type\":\"USER_UPSERT\",\"userId\":\"u1\",\"username\":\"alice\",\"realmRoles\":[\"r1\"]}",
                SwitchyardPayload.class);
        assertNull(upsert.credentials());
        assertNull(upsert.groups(), "an absent field is not managed by the item");
        SwitchyardPayload sync = mapper.readValue("{\"type\":\"SESSION_SYNC\",\"sessionId\":\"s1\",\"userId\":\"u1\",\"started\":1,\"clientSessions\":[]}",
                SwitchyardPayload.class);
        assertNull(((SessionSync) sync).offline(), "an online session");
        assertEquals(List.of(), ClearFields.of(sync).clientIds(), "no client sessions differs from unmanaged ones");
        SwitchyardPayload logout = mapper.readValue("{\"type\":\"SESSION_LOGOUT\",\"sessionId\":\"s1\",\"userId\":\"u1\"}", SwitchyardPayload.class);
        assertEquals(new SessionLogout("s1", "u1"), logout);
        assertNull(((SessionLogout) logout).offline(), "an online session");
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
                {"schemaVersion":3,"batchId":"6f1c2b7e-0a7d-4a43-9d1e-2b1f6f0d9a11","sourceCluster":"GREEN","sourceVersion":"26.8.2","realm":"r","createdAt":1,
                 "future":{"x":1},"userIds":["u1"],
                 "items":[{"type":"SESSION_LOGOUT","clear":{"sessionId":"s1","future":1},"nonce":"bg==","body":"Yg==","future":true}]}""";

        SwitchyardBatch batch = mapper.readValue(json, SwitchyardBatch.class);

        assertEquals(ClusterName.GREEN, batch.sourceCluster());
        assertEquals("s1", batch.items().get(0).clear().sessionId());
        assertInstanceOf(SessionLogout.class, mapper.readValue("{\"type\":\"SESSION_LOGOUT\",\"sessionId\":\"s1\",\"userId\":\"u1\",\"future\":true}",
                SwitchyardPayload.class));
        assertEquals("c", ((SessionSync) mapper.readValue(
                "{\"type\":\"SESSION_SYNC\",\"sessionId\":\"s1\",\"userId\":\"u1\",\"clientSessions\":[{\"clientId\":\"c\",\"future\":1}]}",
                SwitchyardPayload.class)).clientSessions().get(0).clientId());
        assertEquals("c1", ((UserUpsert) mapper.readValue("{\"type\":\"USER_UPSERT\",\"userId\":\"u1\",\"credentials\":[{\"id\":\"c1\",\"future\":1}]}",
                SwitchyardPayload.class)).credentials().get(0).id());
    }

    @Test
    void unknownTypeFailsTheBodyButNotTheBatch() throws Exception {
        String json = """
                {"schemaVersion":3,"batchId":"6f1c2b7e-0a7d-4a43-9d1e-2b1f6f0d9a11","sourceCluster":"BLUE","sourceVersion":"26.6.4","realm":"r","createdAt":1,
                 "userIds":["u1"],"items":[{"type":"USER_MERGE","clear":{"userId":"u1"},"nonce":"bg==","body":"Yg=="}]}""";

        assertEquals("USER_MERGE", mapper.readValue(json, SwitchyardBatch.class).items().get(0).type());
        assertEquals(List.of("USER_MERGE u1"), BatchSummary.of(UUID.randomUUID(), "r", mapper.readValue(json, SwitchyardBatch.class).items()).items());
        assertThrows(InvalidTypeIdException.class, () -> mapper.readValue("{\"type\":\"USER_MERGE\",\"userId\":\"u1\"}", SwitchyardPayload.class));
    }

    /** D-106: one value per type, read by the proxy, and nothing that the body alone should carry. */
    @Test
    void clearFieldsOfEachType() {
        SessionSync sync = new SessionSync("s1", "u1", "alice", "10.0.0.1", "openid-connect", false, 1, 2, "LOGGED_IN", Map.of("n", "v"),
                List.of(new ClientSessionSnapshot("app", null, null, 1, 2, Map.of()), new ClientSessionSnapshot("other", null, null, 1, 2, Map.of())), true);
        assertEquals(new ClearFields("u1", "s1", true, List.of("app", "other"), null, null, null, null, null, null, null), ClearFields.of(sync));
        assertEquals(new ClearFields("u1", "s1", null, null, null, null, null, null, null, null, null), ClearFields.of(new SessionLogout("s1", "u1")));
        assertEquals(new ClearFields(null, "s1", false, null, null, null, null, null, null, null, null), ClearFields.of(new SessionLogout("s1", null, false)));
        assertEquals(new ClearFields("u1", null, null, null, "app", null, null, null, null, null, null), ClearFields.of(new GrantRevoke("u1", "app", true)));
        assertEquals(new ClearFields(null, null, null, null, null, SingleUseKeys.hash("k"), 5L, null, null, null, null),
                ClearFields.of(new SingleUsePut("k", 5L, Map.of("n", "v"))));
        assertEquals(new ClearFields(null, null, null, null, null, SingleUseKeys.hash("k"), null, null, null, null, null),
                ClearFields.of(new SingleUseRemove("k")));
        assertEquals(new ClearFields(null, null, null, null, null, null, 7L, "t1", null, null, null), ClearFields.of(new TokenRevoke("t1", 7L)));
        assertEquals(new ClearFields(null, null, null, null, null, null, null, null, "e1", "LOGIN", 5L),
                ClearFields.of(new StoredEvent(new StoredEvent.Event("e1", 5L, "LOGIN", "r", "app", "u1", "s1", "10.1.2.3", null, Map.of()))));
        assertEquals(new ClearFields(null, null, null, null, null, null, null, null, "a1", "UPDATE", 6L),
                ClearFields.of(new StoredAdminEvent(new StoredAdminEvent.Event("a1", 6L, "r", null, "UPDATE", "USER", "users/u1", "{}", null, null))));
        for (SwitchyardPayload user : List.<SwitchyardPayload>of(new UserLogout("u1"), new UserDelete("u1"), new UserSessions("u1", List.of(), List.of()),
                new FederatedUserUpsert("u1", "f", null, null, null, null, null, null, null, null, null, null, null, null, null))) {
            assertEquals(new ClearFields("u1", null, null, null, null, null, null, null, null, null, null), ClearFields.of(user), user.toString());
        }
    }

    /** R-WIRE-16: the authenticated data binds the header's schema version, key ID, realm and source version with the type and clear fields, not the JSON. */
    @Test
    void associatedDataIndependentOfJsonOrderAndOfTheBatchIdSourceTimeAndPosition() throws Exception {
        List<SwitchyardPayload> payloads = List.of(new UserLogout("u1"), new SessionLogout("s1", "u1", true));
        SwitchyardBatch batch = batch(UUID.randomUUID(), ClusterName.BLUE, "r", List.of("u1"), List.of("s1"), null, payloads, null);
        SwitchyardItem item = batch.items().get(1);
        byte[] expected = AssociatedData.of(batch, item);

        SwitchyardBatch other = new SwitchyardBatch(batch.schemaVersion(), UUID.randomUUID(), ClusterName.GREEN, batch.sourceVersion(), batch.keyId(),
                batch.realm(), 42L, List.of(), null, null, List.of(item), Boolean.TRUE, null, null);
        assertArrayEquals(expected, AssociatedData.of(other, other.items().get(0)), "another batch ID, source, time, position");

        String reordered = """
                {"items":[{"body":"Yg==","nonce":"bg==","clear":{"offline":true,"userId":"u1","sessionId":"s1"},"type":"SESSION_LOGOUT"}],
                 "realm":"r","keyId":"0123456789abcdef","sourceVersion":"26.6.4","schemaVersion":6}""";
        SwitchyardBatch parsed = mapper.readValue(reordered, SwitchyardBatch.class);
        assertArrayEquals(expected, AssociatedData.of(parsed, parsed.items().get(0)), "another JSON field order");

        ClearFields clear = item.clear();
        for (byte[] changed : List.of(AssociatedData.of(3, batch.keyId(), "r", "26.6.4", null, item.type(), null, null, clear),
                AssociatedData.of(5, "fedcba9876543210", "r", "26.6.4", null, item.type(), null, null, clear),
                AssociatedData.of(5, batch.keyId(), "other", "26.6.4", null, item.type(), null, null, clear),
                AssociatedData.of(5, batch.keyId(), "r", "26.8.2", null, item.type(), null, null, clear),
                AssociatedData.of(5, batch.keyId(), "r", "26.6.4", null, "SESSION_SYNC", null, null, clear),
                AssociatedData.of(5, batch.keyId(), "r", "26.6.4", null, item.type(), null, null, ClearFields.of(new SessionLogout("s1", "u2", true))),
                AssociatedData.of(5, batch.keyId(), "r", "26.6.4", null, item.type(), null, null, ClearFields.of(new SessionLogout("s1", "u1", null))))) {
            assertFalse(java.util.Arrays.equals(expected, changed));
        }
        // the length prefixes keep a value from moving into its neighbour
        assertFalse(java.util.Arrays.equals(AssociatedData.of(5, "ab", "c", "v", null, "T", null, null, ClearFields.NONE),
                AssociatedData.of(5, "a", "bc", "v", null, "T", null, null, ClearFields.NONE)));
    }

    private static final String EPOCH = "6f1c1b5e-0c53-4c0e-9a55-2d8a4f7f9a10";

    private static SwitchyardBatch protectedBatch(String epoch, UUID attemptId, SwitchyardItem... items) {
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "0123456789abcdef", "r", 1L, List.of("u1"),
                null, null, List.of(items), null, epoch, attemptId);
    }

    private static SwitchyardItem protectedItem(String obligationId, UUID groupId) {
        return SwitchyardItem.of(new UserLogout("u1"), NONCE, BODY, obligationId, groupId);
    }

    /** R-WIRE-17, R-WIRE-18: the epoch, attempt, obligation and group IDs survive JSON, and a rebuilt batch keeps all but the batch ID and items. */
    @Test
    void epochAndObligationsSurviveJsonAndRebatching() throws Exception {
        SwitchyardItem first = protectedItem("o1", UUID.randomUUID());
        SwitchyardItem second = protectedItem("o2", UUID.randomUUID());
        SwitchyardBatch batch = protectedBatch(EPOCH, UUID.randomUUID(), first, second);
        assertEquals(batch, mapper.readValue(mapper.writeValueAsString(batch), SwitchyardBatch.class));

        UUID newId = UUID.randomUUID();
        SwitchyardBatch rebuilt = batch.rebuilt(newId, List.of(second));
        assertEquals(newId, rebuilt.batchId());
        assertEquals(EPOCH, rebuilt.recordingEpoch());
        assertEquals(batch.attemptId(), rebuilt.attemptId());
        assertEquals(List.of(second), rebuilt.items());
        assertEquals("o2", rebuilt.items().get(0).obligationId());
        assertEquals(second.groupId(), rebuilt.items().get(0).groupId());
        assertArrayEquals(AssociatedData.of(batch, second), AssociatedData.of(rebuilt, rebuilt.items().get(0)));
    }

    @Test
    void associatedDataBindsEpochObligationAndGroup() {
        UUID group = UUID.randomUUID();
        SwitchyardItem item = protectedItem("o1", group);
        SwitchyardBatch batch = protectedBatch(EPOCH, UUID.randomUUID(), item);
        byte[] expected = AssociatedData.of(batch, item);

        assertFalse(java.util.Arrays.equals(expected,
                AssociatedData.of(protectedBatch("1c3b0f0e-7f0a-4a6e-8a53-0f6a6f5c1b22", batch.attemptId(), item), item)), "another epoch");
        assertFalse(java.util.Arrays.equals(expected, AssociatedData.of(batch, protectedItem("o2", group))), "another obligation");
        assertFalse(java.util.Arrays.equals(expected, AssociatedData.of(batch, protectedItem("o1", UUID.randomUUID()))), "another group");
        assertFalse(java.util.Arrays.equals(expected, AssociatedData.of(batch, protectedItem(null, null))), "no IDs");
        assertArrayEquals(expected, AssociatedData.of(protectedBatch(EPOCH, UUID.randomUUID(), item), item), "another attempt");
    }

    @Test
    void strictValidationAcceptsProtectedBatches() {
        UUID attempt = UUID.randomUUID();
        assertEquals(List.of(), WireValidation.strict(protectedBatch(EPOCH, attempt, protectedItem("o1", UUID.randomUUID()))));
        assertEquals(List.of(), WireValidation.strict(protectedBatch(EPOCH, null, protectedItem("o1", UUID.randomUUID()))), "a batch with items needs no attempt ID");
    }

    @Test
    void strictValidationRejectsMissingOrMisplacedIds() {
        UUID attempt = UUID.randomUUID();
        SwitchyardItem protectedItem = protectedItem("o1", UUID.randomUUID());
        assertEquals(List.of("missing recordingEpoch"), WireValidation.strict(protectedBatch(null, attempt, protectedItem)));
        assertEquals(List.of("recordingEpoch is not a UUID"), WireValidation.strict(protectedBatch("epoch-1", attempt, protectedItem)));
        assertEquals(List.of("missing attemptId"), WireValidation.strict(protectedBatch(EPOCH, null)));
        assertEquals(1, WireValidation.strict(protectedBatch(EPOCH, attempt, protectedItem(null, UUID.randomUUID()))).size());
        assertEquals(1, WireValidation.strict(protectedBatch(EPOCH, attempt, protectedItem("o1", null))).size());
        SwitchyardBatch old = protectedBatch(EPOCH, attempt, protectedItem);
        assertEquals(1, WireValidation.strict(new SwitchyardBatch(3, old.batchId(), old.sourceCluster(), old.sourceVersion(), old.keyId(), old.realm(),
                old.createdAt(), old.userIds(), null, null, old.items(), null, EPOCH, attempt)).size());
    }

    @Test
    void roundTripOfTheCaptureRecordAndTheControllerBodies() throws Exception {
        CaptureRecord record = new CaptureRecord(CaptureState.RECORDING, 7L, CaptureRoute.DIRECT, 12L, ClusterName.GREEN, EPOCH, "clone-1");
        assertEquals(record, mapper.readValue(mapper.writeValueAsString(record), CaptureRecord.class));
        CaptureRecord sleeping = new CaptureRecord(CaptureState.SLEEPING, null, null, 12L, ClusterName.BLUE, null, null);
        assertEquals(sleeping, mapper.readValue(mapper.writeValueAsString(sleeping), CaptureRecord.class));

        IngestResponse response = new IngestResponse(5, DeliveryOutcome.QUEUED, "queue-1");
        assertEquals(response, mapper.readValue(mapper.writeValueAsString(response), IngestResponse.class));
        RoutingDecision decision = new RoutingDecision(3, ClusterName.GREEN, CaptureState.RECORDING, CaptureRoute.PROXY, EPOCH, "DRAINING", ClusterName.BLUE, 99L);
        assertEquals(decision, mapper.readValue(mapper.writeValueAsString(decision), RoutingDecision.class));
        RoutingDecision sleep = new RoutingDecision(4, ClusterName.GREEN, CaptureState.SLEEPING, CaptureRoute.PROXY, null, null, null, null, EPOCH);
        assertEquals(sleep, mapper.readValue(mapper.writeValueAsString(sleep), RoutingDecision.class));
        NodeReply reply = new NodeReply("queue-1", true, false, 30_000, 1L);
        assertEquals(reply, mapper.readValue(mapper.writeValueAsString(reply), NodeReply.class));
        ObligationOutcomes outcomes = new ObligationOutcomes(ClusterName.BLUE, "r", EPOCH,
                List.of(new ObligationOutcomes.Attempt(UUID.randomUUID(), List.of(), null), new ObligationOutcomes.Attempt(UUID.randomUUID(),
                        List.of(new ObligationOutcomes.Failure("o2", UUID.randomUUID(), true, "expired", null, null)), null)), false);
        assertEquals(outcomes, mapper.readValue(mapper.writeValueAsString(outcomes), ObligationOutcomes.class));
    }

    @Test
    void roundTripOfCrossingRefusalsListsAndReleases() throws Exception {
        CrossingChange end = new CrossingChange("o1", List.of("t1", "t2"), null, CrossingChange.Reason.END);
        CrossingChange listed = new CrossingChange("o2", null, "c1", CrossingChange.Reason.LISTED);
        CrossingChange.Refusal refusal = CrossingChange.Refusal.of(List.of(end, listed));
        String json = mapper.writeValueAsString(refusal);
        assertTrue(json.contains("\"error\":\"CROSSING_CHANGE\""), json);
        assertTrue(json.contains("\"reason\":\"end\"") && json.contains("\"reason\":\"listed\""), json);
        assertEquals(refusal, mapper.readValue(json, CrossingChange.Refusal.class));
        assertEquals(List.of(), mapper.readValue("{\"refusedObligationId\":\"o3\",\"reason\":\"serving\"}", CrossingChange.class).refusingObligationIds());

        ApplyAnswer.Listing listing = new ApplyAnswer.Listing("o1", List.of(new ApplyAnswer.ListedAttempt(UUID.randomUUID(), List.of("t1", "t2"))));
        ApplyAnswer answer = new ApplyAnswer(List.of(listing));
        assertEquals(answer, mapper.readValue(mapper.writeValueAsString(answer), ApplyAnswer.class));
        assertEquals(new ApplyAnswer(null), mapper.readValue("{}", ApplyAnswer.class));

        ObligationOutcomes outcomes = new ObligationOutcomes(ClusterName.GREEN, "r", EPOCH, List.of(
                new ObligationOutcomes.Attempt(UUID.randomUUID(), null, List.of(listing)),
                new ObligationOutcomes.Attempt(UUID.randomUUID(), List.of(new ObligationOutcomes.Failure("o1", UUID.randomUUID(), true,
                        CrossingChange.Refusal.ERROR, end, null)), null)), true);
        assertEquals(outcomes, mapper.readValue(mapper.writeValueAsString(outcomes), ObligationOutcomes.class));

        Release release = new Release(ClusterName.BLUE, "r", EPOCH, List.of("o1", "o2"));
        assertEquals(release, mapper.readValue(mapper.writeValueAsString(release), Release.class));
    }

    // R-WIRE-20, R-WIRE-21
    @Test
    void version6CarriesMissingReferencesAndTheAdmission() throws Exception {
        MissingReference.Refusal refusal = MissingReference.Refusal.of(2, new MissingReference(MissingReference.Kind.CLIENT_ROLE, "app/editor"));
        String json = mapper.writeValueAsString(refusal);
        assertEquals("{\"error\":\"missing_reference\",\"item\":2,\"kind\":\"client_role\",\"name\":\"app/editor\"}", json);
        assertEquals(refusal, mapper.readValue(json, MissingReference.Refusal.class));
        assertEquals(new MissingReference(MissingReference.Kind.CLIENT_ROLE, "app/editor"), refusal.missing());

        ObligationOutcomes outcomes = new ObligationOutcomes(ClusterName.BLUE, "r", EPOCH, List.of(new ObligationOutcomes.Attempt(UUID.randomUUID(),
                List.of(new ObligationOutcomes.Failure("o1", UUID.randomUUID(), true, MissingReference.Refusal.ERROR, null, refusal.missing())), null)),
                true);
        String outcomesJson = mapper.writeValueAsString(outcomes);
        assertTrue(outcomesJson.contains("\"accepting\":true"), outcomesJson);
        assertEquals(outcomes, mapper.readValue(outcomesJson, ObligationOutcomes.class));

        Admission admission = new Admission(false, true);
        assertEquals("{\"accepting\":false,\"peerReady\":true}", mapper.writeValueAsString(admission));
        assertEquals(admission, mapper.readValue(mapper.writeValueAsString(admission), Admission.class));

        assertTrue(WireCodes.APPLY.contains("missing_reference"));
    }

    @Test
    void ingestResponseUsesLowerCaseOutcome() throws Exception {
        String json = mapper.writeValueAsString(new IngestResponse(42, DeliveryOutcome.QUEUED, null));

        assertEquals("{\"seqId\":42,\"outcome\":\"queued\"}", json);
        assertEquals(new IngestResponse(42, DeliveryOutcome.QUEUED, null), mapper.readValue(json, IngestResponse.class));
    }

    @Test
    void credentialMaterialIsNotInToString() {
        CredentialSnapshot credential = new CredentialSnapshot("c2", "otp", "phone", 1L, "{\"value\":\"secret-seed\"}", "{}");
        IdentityProviderLink link = new IdentityProviderLink("idp", "idp-user", "alice", "{\"access_token\":\"secret-token\"}");
        UserUpsert upsert = new UserUpsert("u1", null, null, null, null, null, null, null, null, null, null, null, null, List.of(credential),
                List.of(link), null, null, null, null, null, null, null);

        assertFalse(upsert.toString().contains("secret-"), upsert.toString());
    }

    private static NodeReport fullNodeReport() {
        return new NodeReport(ClusterName.BLUE, "node-1", CaptureState.RECORDING, CaptureRoute.DIRECT, true, true, 1_700_000_000_000L, 60_000L, "kc-blue",
                new NodeReport.View("v7", List.of("node-1", "node-2")),
                List.of(new NodeReport.CacheCluster("kc-blue", List.of("node-1", "node-2")), new NodeReport.CacheCluster("kc-green", List.of("node-3"))),
                new NodeReport.Facts("1.0.0", "26.6.4", "0123456789abcdef", 300L,
                        Map.of("user", List.of("switchyard"), "events-store", List.of("switchyard")), List.of("single-use-objects")),
                1_700_000_000_000L);
    }

    @Test
    void nodeReportRoundTrips() throws Exception {
        NodeReport report = fullNodeReport().withProcess(UUID.randomUUID(), 2).withControllerAhead(-120L);
        assertEquals(report, mapper.readValue(mapper.writeValueAsString(report), NodeReport.class));
        NodeReport departure = report.asDeparture();
        assertEquals(departure, mapper.readValue(mapper.writeValueAsString(departure), NodeReport.class));
        assertTrue(departure.withSentAt(2L).departing());
        assertTrue(departure.withProcess(departure.incarnation(), departure.sequence()).departing());
        assertEquals(report.incarnation(), report.withSentAt(2L).incarnation());
        assertEquals(2, report.withSentAt(2L).sequence());
        assertTrue(report.withSentAt(2L).peerConfigured());
        assertTrue(report.withPeerProbe(false, 3L).peerConfigured());
    }

    @Test
    void nodeReportWithoutTransportRoundTrips() throws Exception {
        NodeReport report = new NodeReport(ClusterName.GREEN, "node-1", CaptureState.SLEEPING, 60_000L, null,
                new NodeReport.View(null, List.of("node-1")), List.of(),
                new NodeReport.Facts("1.0.0", "26.6.4", "0123456789abcdef", 300L, Map.of(), List.of()), 1L);
        NodeReport read = mapper.readValue(mapper.writeValueAsString(report), NodeReport.class);

        assertEquals(report, read);
        assertNull(read.cacheCluster());
        assertNull(read.view().id());
        assertEquals(CaptureRoute.PROXY, read.route());
        assertNull(read.peerReachable());
        assertNull(read.peerCheckedAt());
    }

    @Test
    void oldNodeReportDefaultsToProxyWithNoPeerCheck() throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode old = mapper.valueToTree(fullNodeReport());
        old.remove(List.of("route", "peerReachable", "peerCheckedAt"));

        NodeReport report = mapper.treeToValue(old, NodeReport.class);

        assertEquals(CaptureRoute.PROXY, report.route());
        assertNull(report.peerReachable());
        assertNull(report.peerCheckedAt());
    }

    @Test
    void nodeReportIgnoresUnknownFields() throws Exception {
        var tree = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.valueToTree(fullNodeReport());
        tree.put("future", 1);
        ((com.fasterxml.jackson.databind.node.ObjectNode) tree.get("view")).put("future", 1);
        ((com.fasterxml.jackson.databind.node.ObjectNode) tree.get("sharedDatabase").get(0)).put("future", 1);
        ((com.fasterxml.jackson.databind.node.ObjectNode) tree.get("facts")).put("future", 1);

        assertEquals(fullNodeReport(), mapper.readValue(tree.toString(), NodeReport.class));
    }
}
