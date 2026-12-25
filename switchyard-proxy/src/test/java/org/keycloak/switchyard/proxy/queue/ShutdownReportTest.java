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
    void notesShuttingDownWhileTheClustersRecordEvenWithAnEmptyQueue() {
        InMemoryEventStore store = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC());
        StateStore states = states();
        assertTrue(new ShutdownReport(store, states).recordingLine().isEmpty());
        states.setCapture(CaptureState.SLEEPING, "test");
        assertTrue(new ShutdownReport(store, states).recordingLine().isEmpty());
        states.setCapture(CaptureState.RECORDING, "test");
        var report = new ShutdownReport(store, states);
        assertEquals(List.of(), report.discardLines());
        assertEquals("The controller shuts down while the clusters record; they keep the changes that need it in their outboxes and send them once a controller runs again",
                report.recordingLine().orElseThrow());
    }

    // R-LOG-10, R-DLV-9: nothing in a discarded queue is lost, so neither line asks the operator to act
    @Test
    void theDiscardedQueueAndTheRecordingNoticeLogAtInfo(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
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
            assertEquals(List.of(java.util.logging.Level.INFO, java.util.logging.Level.INFO), levels);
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
            assertTrue(lines.getFirst().endsWith(", and 1 parked keys; the clusters keep these changes in their outboxes and send them again to the next controller, "
                    + "apart from 5 echoes of sign-outs and deletions that GREEN already holds"), lines.getFirst());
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
        assertTrue(lines.getFirst().contains(", and 0 parked keys; the clusters keep these changes"), lines.getFirst());
        assertFalse(lines.getFirst().contains("secret"), lines.getFirst());
        assertFalse(lines.getFirst().contains(id.toString()), lines.getFirst());
        assertFalse(lines.getFirst().contains("to resync, send"), lines.getFirst());
    }

    // R-DLV-9, L-56: a batch with an attempt comes back from its source; an echo, which has none, repeats what its target already holds
    @Test
    void countsTheEchoesApartFromTheBatchesTheirSourcesSendAgain(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var store = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC(), dir, new ObjectMapper().findAndRegisterModules());
        try {
            var report = new ShutdownReport(store, states());
            var limits = new SwitchyardEventStore.Limits(300, 16L * 1024 * 1024 + 100_000, true);
            for (int i = 0; i < 4; i++) {
                store.store(OutcomeLedgerTest.attempt(InMemoryEventStoreTest.itemBatch(ClusterName.BLUE, InMemoryEventStoreTest.upsert("u" + i)), UUID.randomUUID(), "o" + i),
                        100, limits, false);
            }
            assertTrue(report.discardLines().getFirst().endsWith("; the clusters keep these changes in their outboxes and send them again to the next controller"),
                    report.discardLines().getFirst());

            store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "echo"), 100, limits, false);

            assertTrue(report.discardLines().getFirst().endsWith("send them again to the next controller, apart from 1 echoes of sign-outs and deletions that GREEN already holds"),
                    report.discardLines().getFirst());
        } finally {
            store.close();
        }
    }
}
