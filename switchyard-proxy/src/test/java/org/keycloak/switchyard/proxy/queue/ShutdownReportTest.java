// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import org.keycloak.switchyard.common.SingleUseKeys;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.UserLogout;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.ingestion.InMemorySequencer;
import org.keycloak.switchyard.proxy.state.InMemoryStateStore;
import org.keycloak.switchyard.proxy.state.StateStore;

class ShutdownReportTest {

    private static StateStore states() {
        return new InMemoryStateStore(Mode.BLUE, Clock.systemUTC());
    }

    // R-PRX-52
    @Test
    void warnsAboutShuttingDownWhileTheClustersRecordEvenWithAnEmptyQueue() {
        InMemoryEventStore store = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC());
        StateStore states = states();
        assertTrue(new ShutdownReport(store, states).recordingLine().isEmpty());
        states.setCapture(CaptureState.SLEEPING, "test");
        assertTrue(new ShutdownReport(store, states).recordingLine().isEmpty());
        states.setCapture(CaptureState.RECORDING, "test");
        var report = new ShutdownReport(store, states);
        assertEquals(List.of(), report.discardLines());
        assertEquals("The proxy shuts down while the clusters record; changes they capture until a proxy runs again do not reach the peer cluster",
                report.recordingLine().orElseThrow());
    }

    // R-LOG-10: a discarded queue is lost work for the operator; the recording-only notice needs none
    @Test
    void theDiscardedQueueLogsAtErrorAndTheRecordingNoticeAtWarn(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var levels = new java.util.ArrayList<java.util.logging.Level>();
        var logger = java.util.logging.Logger.getLogger(ShutdownReport.class.getName());
        var handler = new java.util.logging.Handler() {
            @Override
            public void publish(java.util.logging.LogRecord record) {
                levels.add(record.getLevel());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(handler);
        var store = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC(), dir, new ObjectMapper().findAndRegisterModules());
        try {
            var limits = new SwitchyardEventStore.Limits(300, 16L * 1024 * 1024 + 100_000, true);
            for (int i = 0; i < 5; i++) {
                store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "u" + i), 100, limits, false);
            }
            StateStore states = states();
            states.setCapture(CaptureState.RECORDING, "test");
            new ShutdownReport(store, states).onShutdown();
            assertEquals(List.of(java.util.logging.Level.SEVERE, java.util.logging.Level.WARNING), levels);
        } finally {
            logger.removeHandler(handler);
            store.close();
        }
    }

    // R-DLV-9, R-DLV-10
    @Test
    void reportsOneLinePerTargetWithItsBatchesInMemoryInDeliveryAndSpilledAndItsParkedKeys(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var store = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC(), dir, new ObjectMapper().findAndRegisterModules());
        try {
            var report = new ShutdownReport(store, states());
            assertEquals(List.of(), report.discardLines());
            var limits = new SwitchyardEventStore.Limits(300, 16L * 1024 * 1024 + 100_000, true);
            for (int i = 0; i < 5; i++) {
                store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "u" + i), 100, limits, false);
            }
            store.claim(ClusterName.GREEN, 1);
            store.store(InMemoryEventStoreTest.itemBatch(ClusterName.GREEN, InMemoryEventStoreTest.upsert("parked-u")), 1,
                    new SwitchyardEventStore.Limits(1_000_000, 1_000_000, false, true), false);

            List<String> lines = report.discardLines();

            assertEquals(1, lines.size());
            assertTrue(lines.getFirst().startsWith("Shutdown discards the queue of GREEN: 3 batches in memory, 1 of them in delivery, and 2 spilled batches, of 500 bytes, seqId 1 to 5, "
                    + "the oldest queued at "), lines.getFirst());
            assertTrue(lines.getFirst().endsWith(", and 1 parked keys; they are lost, so clone the database of BLUE again "
                    + "or resync the users who changed since then"), lines.getFirst());
        } finally {
            store.close();
        }
    }

    // R-DLV-9, R-CFG-4
    @Test
    void namesNeitherBatchesNorItemsNorUsersNorResyncBodies() {
        InMemoryEventStore store = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC());
        UUID id = UUID.randomUUID();
        store.store(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, id, ClusterName.BLUE, "26.6.4", "0123456789abcdef", "secret-realm", 0L,
                List.of("secret-user"), List.of("secret-session"), List.of(SingleUseKeys.hash("secret-key")),
                List.of(SwitchyardItem.of(new UserLogout("secret-user"), NONCE, BODY, null, null),
                        SwitchyardItem.of(new SingleUsePut("secret-key", 9L, Map.of("n", "secret-note")), NONCE, BODY, null, null)),
                null, null, null, null));
        store.claim(ClusterName.GREEN, 1);
        store.store(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "0123456789abcdef", "secret-realm", 0L,
                List.of("secret-user"), List.of(), null, List.of(SwitchyardItem.of(new UserLogout("secret-user"), NONCE, BODY, null, null)), null, null, null, null));

        List<String> lines = new ShutdownReport(store, states()).discardLines();

        assertEquals(1, lines.size());
        assertTrue(lines.getFirst().startsWith("Shutdown discards the queue of GREEN: 2 batches in memory, 1 of them in delivery, and 0 spilled batches, of "), lines.getFirst());
        assertTrue(lines.getFirst().contains("seqId 1 to 2"), lines.getFirst());
        assertTrue(lines.getFirst().contains(", and 0 parked keys; they are lost, so clone the database of BLUE again"), lines.getFirst());
        assertFalse(lines.getFirst().contains("secret"), lines.getFirst());
        assertFalse(lines.getFirst().contains(id.toString()), lines.getFirst());
        assertFalse(lines.getFirst().contains("to resync, send"), lines.getFirst());
    }

    // R-DLV-9: a batch with an attempt is not lost, as its source keeps its obligations and sends them again to the next controller
    @Test
    void separatesTheBatchesWhoseSourcesSendThemAgainFromTheLostOnes(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var store = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC(), dir, new ObjectMapper().findAndRegisterModules());
        try {
            var report = new ShutdownReport(store, states());
            var limits = new SwitchyardEventStore.Limits(300, 16L * 1024 * 1024 + 100_000, true);
            for (int i = 0; i < 4; i++) {
                store.store(OutcomeLedgerTest.attempt(InMemoryEventStoreTest.itemBatch(ClusterName.BLUE, InMemoryEventStoreTest.upsert("u" + i)), UUID.randomUUID(), "o" + i),
                        100, limits, false);
            }
            assertEquals(List.of(true), report.discards().stream().map(ShutdownReport.Discard::recoverable).toList());
            assertTrue(report.discardLines().getFirst().endsWith("; all of them carry an attempt, so their sources send them again to the next controller"),
                    report.discardLines().getFirst());

            store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "plain"), 100, limits, false);

            var mixed = report.discards().getFirst();
            assertFalse(mixed.recoverable());
            assertTrue(mixed.text().endsWith("; 4 of them carry an attempt, so their sources send them again to the next controller, but the other 1 batches and the parked keys "
                    + "are lost, so clone the database of BLUE again or resync the users who changed since then"), mixed.text());
        } finally {
            store.close();
        }
    }
}
