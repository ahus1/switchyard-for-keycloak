// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.proxy.TestBodies.BODY;
import static org.keycloak.switchyard.proxy.TestBodies.NONCE;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SingleUseKeys;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.common.SingleUseRemove;
import org.keycloak.switchyard.common.StoredAdminEvent;
import org.keycloak.switchyard.common.StoredEvent;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.TokenRevoke;
import org.keycloak.switchyard.common.UserLogout;

class ShutdownReportTest {

    private static StateStore states() {
        return new InMemoryStateStore(Mode.BLUE, Clock.systemUTC());
    }

    // R-PRX-52
    @Test
    void warnsAboutShuttingDownWhileTheClustersRecordEvenWithAnEmptyQueue() {
        InMemoryEventStore store = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC());
        StateStore states = states();
        assertTrue(new ShutdownReport(store, new ObjectMapper(), states).recordingLine().isEmpty());
        states.setCapture(CaptureState.SLEEPING, "test");
        assertTrue(new ShutdownReport(store, new ObjectMapper(), states).recordingLine().isEmpty());
        states.setCapture(CaptureState.RECORDING, "test");
        var report = new ShutdownReport(store, new ObjectMapper(), states);
        assertEquals(List.of(), report.lines());
        assertEquals("The proxy shuts down while the clusters record; changes they capture until a proxy runs again do not reach the peer cluster",
                report.recordingLine().orElseThrow());
    }

    // R-DLV-9
    @Test
    void reportsOneLinePerTargetWithASpillOrParkedKeysWithoutReadingTheFiles(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var store = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC(), dir, new ObjectMapper().findAndRegisterModules());
        try {
            var report = new ShutdownReport(store, new ObjectMapper(), states());
            assertEquals(List.of(), report.spillLines());
            var limits = new SwitchyardEventStore.Limits(300, 16L * 1024 * 1024 + 100_000, true);
            for (int i = 0; i < 5; i++) {
                store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "u" + i), 100, limits, false);
            }
            store.store(InMemoryEventStoreTest.itemBatch(ClusterName.GREEN, InMemoryEventStoreTest.upsert("parked-u")), 1,
                    new SwitchyardEventStore.Limits(1_000_000, 1_000_000, false, true), false);

            List<String> lines = report.spillLines();

            assertEquals(1, lines.size());
            assertTrue(lines.getFirst().startsWith("Shutdown discards the spill of GREEN: 2 spilled batches of 200 bytes, seqId 4 to 5, the oldest queued at "), lines.getFirst());
            assertTrue(lines.getFirst().contains("and 1 parked keys; they are lost with the spill, so clone the database of the other cluster again "
                    + "or resync the users who changed since then (L-4)"), lines.getFirst());
            assertEquals(3, report.lines().size(), "the batches in memory keep their lines");
        } finally {
            store.close();
        }
    }

    // R-DLV-9
    @Test
    void reportsEveryOpenBatchWithItsResyncRequest() {
        InMemoryEventStore store = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC());
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        store.store(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, first, ClusterName.BLUE, "26.6.4", "0123456789abcdef", "realm", 0L,
                List.of("u1"), List.of(), null, List.of(SwitchyardItem.of(new UserLogout("u1"), NONCE, BODY)), null, null));
        store.store(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, second, ClusterName.BLUE, "26.6.4", "0123456789abcdef", "realm", 0L,
                List.of("u2"), List.of("s1"), null, List.of(SwitchyardItem.of(new SessionLogout("s1", "u2"), NONCE, BODY)), null, null));
        store.claim(ClusterName.GREEN, 1);

        assertEquals(List.of(
                "Shutdown discarded in-flight batch 1 from BLUE for GREEN: batch " + first + " of realm realm with [USER_LOGOUT u1]; "
                        + "to resync, send {\"users\":[\"u1\"],\"sessions\":[]}",
                "Shutdown discarded queued batch 2 from BLUE for GREEN: batch " + second + " of realm realm with [SESSION_LOGOUT s1 of u2]; "
                        + "to resync, send {\"users\":[],\"sessions\":[{\"id\":\"s1\",\"userId\":\"u2\"}]}"),
                new ShutdownReport(store, new ObjectMapper(), states()).lines());
    }

    // R-DLV-9, R-CFG-4
    @Test
    void reportsHashesAndTokenIdsNeverKeysOrNotes() {
        InMemoryEventStore store = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC());
        UUID id = UUID.randomUUID();
        store.store(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, id, ClusterName.BLUE, "26.6.4", "0123456789abcdef", "realm", 0L, List.of(), List.of(),
                List.of(SingleUseKeys.hash("secret-key"), SingleUseKeys.revokedTokenHash("t1")),
                List.of(SwitchyardItem.of(new SingleUsePut("secret-key", 9L, Map.of("n", "secret-note")), NONCE, BODY), SwitchyardItem.of(new SingleUseRemove("secret-key"), NONCE, BODY), SwitchyardItem.of(new TokenRevoke("t1", 7L), NONCE, BODY)),
                null, null));

        assertEquals(List.of("Shutdown discarded queued batch 1 from BLUE for GREEN: batch " + id + " of realm realm with ["
                + "SINGLE_USE_PUT " + SingleUseKeys.hash("secret-key") + " expires 9, SINGLE_USE_REMOVE " + SingleUseKeys.hash("secret-key")
                + ", TOKEN_REVOKE t1 expires 7]; to resync, send {\"users\":[],\"sessions\":[],\"revokedTokens\":[{\"id\":\"t1\",\"expiresAt\":7}]}"),
                new ShutdownReport(store, new ObjectMapper(), states()).lines());
    }

    // R-DLV-9, R-CFG-4
    @Test
    void reportsStoredEventsWithTheirResyncEntriesButNoDetails() {
        InMemoryEventStore store = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC());
        UUID id = UUID.randomUUID();
        store.store(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, id, ClusterName.BLUE, "26.6.4", "0123456789abcdef", "realm", 0L, List.of(), List.of(), null,
                List.of(SwitchyardItem.of(new StoredEvent(new StoredEvent.Event("e1", 5L, "LOGIN", "r", "app", "u1", "s1", "10.1.2.3", null, Map.of("k", "secret-detail"))), NONCE, BODY),
                        SwitchyardItem.of(new StoredAdminEvent(new StoredAdminEvent.Event("a1", 6L, "r", new StoredAdminEvent.AuthDetails("master", "cli", "admin1", "10.4.5.6"),
                                "UPDATE", "USER", "users/u1", "secret-representation", null, null)), NONCE, BODY)),
                null, null));

        assertEquals(List.of("Shutdown discarded queued batch 1 from BLUE for GREEN: batch " + id + " of realm realm with ["
                + "STORED_EVENT e1 LOGIN at 5, STORED_ADMIN_EVENT a1 UPDATE at 6]; to resync, send {\"users\":[],\"sessions\":[],"
                + "\"events\":[{\"id\":\"e1\",\"time\":5}],\"adminEvents\":[{\"id\":\"a1\",\"time\":6}]}"),
                new ShutdownReport(store, new ObjectMapper(), states()).lines());
    }
}
