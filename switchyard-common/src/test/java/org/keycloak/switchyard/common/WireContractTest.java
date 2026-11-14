// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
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
    void roundTripOfEveryItemType() throws Exception {
        SwitchyardBatch batch = new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.OLD, "switchyard",
                1_700_000_000_000L, List.of("u1"), List.of(
                        new UserUpsert("u1", "alice", "alice@example.org", true, "Alice", "Example", true, 1_600_000_000_000L,
                                new PasswordCredential("c1", "password", 1_600_000_000_000L, "{\"value\":\"h\"}", "{\"hashIterations\":5}", 10),
                                List.of("switchyard-user")),
                        new SessionSync("s1", "u1", "alice", "10.0.0.1", "openid-connect", false, 1_700_000_000, 1_700_000_010,
                                Map.of("n", "v"), List.of(new ClientSessionSnapshot("switchyard-app", "https://app.example/callback", null,
                                        1_700_000_000, 1_700_000_010, Map.of("startedAt", "1700000000")))),
                        new SessionLogout("s1", "u1")));

        String json = mapper.writeValueAsString(batch);

        assertEquals(batch, mapper.readValue(json, SwitchyardBatch.class));
        assertEquals(List.of("USER_UPSERT", "SESSION_SYNC", "SESSION_LOGOUT"),
                mapper.readTree(json).get("items").valueStream().map(item -> item.get("type").asText()).toList());
    }

    @Test
    void absentFieldsStayNull() throws Exception {
        UserUpsert upsert = (UserUpsert) mapper.readValue("{\"type\":\"USER_UPSERT\",\"userId\":\"u1\"}", SwitchyardPayload.class);

        assertEquals(new UserUpsert("u1", null, null, null, null, null, null, null, null, null), upsert);
    }

    @Test
    void unknownFieldsAreIgnored() throws Exception {
        String json = """
                {"schemaVersion":1,"batchId":"6f1c2b7e-0a7d-4a43-9d1e-2b1f6f0d9a11","sourceCluster":"NEW","realm":"r","createdAt":1,
                 "future":{"x":1},"userIds":["u1"],
                 "items":[{"type":"SESSION_LOGOUT","sessionId":"s1","userId":"u1","future":true},
                          {"type":"SESSION_SYNC","sessionId":"s1","userId":"u1","clientSessions":[{"clientId":"c","future":1}]},
                          {"type":"USER_UPSERT","userId":"u1","password":{"id":"c1","future":1}}]}""";

        SwitchyardBatch batch = mapper.readValue(json, SwitchyardBatch.class);

        assertEquals(ClusterName.NEW, batch.sourceCluster());
        assertInstanceOf(SessionLogout.class, batch.items().get(0));
        assertEquals("c", ((SessionSync) batch.items().get(1)).clientSessions().get(0).clientId());
        assertEquals("c1", ((UserUpsert) batch.items().get(2)).password().id());
    }

    @Test
    void unknownTypeFailsTheBatch() {
        String json = """
                {"schemaVersion":1,"batchId":"6f1c2b7e-0a7d-4a43-9d1e-2b1f6f0d9a11","sourceCluster":"OLD","realm":"r","createdAt":1,
                 "userIds":["u1"],"items":[{"type":"SESSION_LOGOUT","sessionId":"s1","userId":"u1"},{"type":"USER_DELETE","userId":"u1"}]}""";

        assertThrows(InvalidTypeIdException.class, () -> mapper.readValue(json, SwitchyardBatch.class));
    }

    @Test
    void ingestResponseUsesLowerCaseOutcome() throws Exception {
        String json = mapper.writeValueAsString(new IngestResponse(42, DeliveryOutcome.QUEUED));

        assertEquals("{\"seqId\":42,\"outcome\":\"queued\"}", json);
        assertEquals(new IngestResponse(42, DeliveryOutcome.QUEUED), mapper.readValue(json, IngestResponse.class));
    }

    @Test
    void passwordSecretIsNotInToString() {
        PasswordCredential credential = new PasswordCredential("c1", "password", 1L, "{\"value\":\"secret-hash\"}", "{}", 10);

        assertFalse(credential.toString().contains("secret-hash"));
    }
}
