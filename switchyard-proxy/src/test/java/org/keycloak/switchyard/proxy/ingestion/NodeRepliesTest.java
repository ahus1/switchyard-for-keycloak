// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.NodeReply;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.queue.InMemoryEventStore;
import org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore.Limits;

class NodeRepliesTest {

    @TempDir
    Path dir;

    private final ReadinessMonitor readiness = new ReadinessMonitor();
    private final AtomicReference<String> epoch = new AtomicReference<>("e1");
    private final EpochGate gate = new EpochGate(readiness, epoch::get);
    private InMemoryEventStore store;
    private NodeReplies replies;

    @BeforeEach
    void open() {
        store = new InMemoryEventStore(new InMemorySequencer(), new InMemoryEventStoreTest.TestClock(), dir, new ObjectMapper().findAndRegisterModules());
        replies = new NodeReplies(store, gate, 30_000);
        readiness.update(ClusterName.GREEN, true);
        gate.joined(ClusterName.GREEN, "e1");
    }

    @AfterEach
    void close() {
        store.close();
    }

    private static NodeReport report(ClusterName cluster, String recordingEpoch) {
        NodeReport report = new NodeReport(cluster, "n1", CaptureState.RECORDING, 1000L, "kc", new NodeReport.View("v1", List.of("n1")), List.of(),
                new NodeReport.Facts("1.0.0", "26.6.4", "key", 300L, Map.of(), List.of()), 1);
        return recordingEpoch == null ? report : report.withRecording(new NodeReport.Recording(recordingEpoch, true, recordingEpoch, 0, null));
    }

    @Test
    void answersWithThePeersQueueAndReadinessForTheReportersEpochOnly() {
        assertEquals(new NodeReply(store.queueId(ClusterName.GREEN), true, true, 30_000, 1L), replies.reply(report(ClusterName.BLUE, "e1"), 1L),
                "R-ING-8, R-ING-11: GREEN's current queue, ready for e1 and idle");
        assertFalse(replies.reply(report(ClusterName.BLUE, "e0"), 1L).targetReady(), "not for an ended epoch");
        assertFalse(replies.reply(report(ClusterName.BLUE, null), 1L).targetReady(), "not for a node without an epoch");
        assertFalse(replies.reply(report(ClusterName.GREEN, "e1"), 1L).targetReady(), "BLUE has not joined the epoch");
        readiness.update(ClusterName.GREEN, false);
        assertFalse(replies.reply(report(ClusterName.BLUE, "e1"), 1L).targetReady(), "GREEN is not ready");
        readiness.update(ClusterName.GREEN, true);
        epoch.set("e2");
        assertFalse(replies.reply(report(ClusterName.BLUE, "e2"), 1L).targetReady(), "GREEN has not joined the new epoch");
    }

    @Test
    void answersBusyForTheDirectionWithWorkAndTheReplacedQueueAfterAPurge() {
        store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "b1"), 10, Limits.inMemory(Long.MAX_VALUE), false).seqIdOrThrow();

        assertFalse(replies.reply(report(ClusterName.BLUE, "e1"), 1L).directionIdle());
        assertTrue(replies.reply(report(ClusterName.GREEN, "e1"), 1L).directionIdle(), "only the direction with work is busy");
        String before = store.queueId(ClusterName.GREEN);
        store.purge(ClusterName.GREEN);

        NodeReply after = replies.reply(report(ClusterName.BLUE, "e1"), 1L);
        assertTrue(after.directionIdle(), "the new incarnation holds nothing");
        assertFalse(before.equals(after.queueId()), "R-DLV-29: the purge replaced the queue the source learns of");
    }
}
