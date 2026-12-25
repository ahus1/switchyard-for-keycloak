// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.CloneBarrierAnswer;
import org.keycloak.switchyard.common.CloneBarrierAnswer.Phase;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.proxy.ingestion.CloneBarrier.Readiness;

/** When the controller may have the active cluster persist the clone-ready marker (R-CAP-26, R-CAP-31, R-TST-30). */
class CloneBarrierTest {

    private static final String EPOCH = "e1";
    private static final long REFRESH = 10_000;
    private static final Instant WAKE = Instant.parse("2030-01-01T00:00:00Z");

    private static final class TestClock extends Clock {
        Instant now = WAKE;

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }

        void advance(long millis) {
            now = now.plusMillis(millis);
        }
    }

    private static final class FakeDatabase implements CloneBarrier.Database {
        final List<Phase> polls = new ArrayList<>();
        final List<Phase> markAnswers = new ArrayList<>();
        final List<String> markers = new ArrayList<>();
        int pollCount;
        RuntimeException markFailure;
        Runnable onPoll = () -> {
        };

        @Override
        public CompletionStage<CloneBarrierAnswer> poll(String epoch) {
            onPoll.run();
            Phase phase = polls.isEmpty() ? Phase.OPEN : polls.get(Math.min(pollCount, polls.size() - 1));
            pollCount++;
            return CompletableFuture.completedFuture(new CloneBarrierAnswer(phase, 1L, phase == Phase.WAITING ? 4_000L : null, null));
        }

        @Override
        public CompletionStage<CloneBarrierAnswer> mark(String epoch, String marker) {
            markers.add(marker);
            if (markFailure != null) {
                return CompletableFuture.failedFuture(markFailure);
            }
            Phase phase = markAnswers.isEmpty() ? Phase.OPEN : markAnswers.get(Math.min(markers.size() - 1, markAnswers.size() - 1));
            CaptureRecord state = phase == Phase.OPEN || phase == Phase.UNVERIFIED
                    ? new CaptureRecord(CaptureState.RECORDING, 1L, null, 1L, null, EPOCH, marker, phase == Phase.OPEN, null, null, null, null)
                    : null;
            return CompletableFuture.completedFuture(new CloneBarrierAnswer(phase, 1L, null, state));
        }
    }

    private final TestClock clock = new TestClock();
    private final FakeDatabase database = new FakeDatabase();
    private CloneBarrier barrier = new CloneBarrier(clock, database);

    private static NodeReport.Recording confirmed() {
        return new NodeReport.Recording(EPOCH, true, EPOCH, 0, null);
    }

    private static NodeReports.Entry node(String name, String cacheCluster, String viewId, List<String> members, NodeReport.Recording recording, boolean silent) {
        var view = cacheCluster == null ? null : new NodeReport.View(viewId, members);
        var report = new NodeReport(ClusterName.BLUE, name, CaptureState.RECORDING, REFRESH, cacheCluster, view,
                cacheCluster == null ? List.of() : List.of(new NodeReport.CacheCluster(cacheCluster, members)), null, 0).withRecording(recording);
        return new NodeReports.Entry(report, WAKE, 1, silent);
    }

    private static NodeReports.Entry viewNode(String name, List<String> members, NodeReport.Recording recording) {
        return node(name, "c1", "v1", members, recording, false);
    }

    private static List<NodeReports.Entry> pair(NodeReport.Recording first, NodeReport.Recording second) {
        var members = List.of("a", "b");
        return List.of(viewNode("a", members, first), viewNode("b", members, second));
    }

    private Readiness step(Instant wakeAt, List<NodeReports.Entry> entries) {
        return barrier.step(EPOCH, wakeAt, () -> entries).toCompletableFuture().join();
    }

    private Readiness step(List<NodeReports.Entry> entries) {
        return step(WAKE, entries);
    }

    private static boolean mentions(Readiness r, String text) {
        return r.reasons().stream().anyMatch(s -> s.contains(text));
    }

    @Test
    void completeViewsGoThroughTheBarrierToReady() {
        var r = step(pair(confirmed(), confirmed()));
        assertEquals(CloneBarrier.Phase.READY, r.phase());
        assertEquals(Boolean.TRUE, r.verified());
        assertEquals(2, r.confirmed());
        assertEquals(2, r.known());
        assertFalse(r.fallback());
        assertEquals(1, database.markers.size());
    }

    @Test
    void drainBlocksAndShowsTheTransactions() {
        var draining = new NodeReport.Recording(EPOCH, true, null, 3, 7_000L);
        var r = step(pair(confirmed(), draining));
        assertEquals(CloneBarrier.Phase.WAITING_FOR_MEMBERS, r.phase());
        assertTrue(mentions(r, "member b waits for 3 open transactions, the oldest 7000 ms old"), r.reasons().toString());
        assertEquals(1, r.confirmed());
        assertEquals(0, database.pollCount);
    }

    @Test
    void notBootstrappedNodeBlocks() {
        var r = step(pair(confirmed(), new NodeReport.Recording(EPOCH, false, null, 0, null)));
        assertTrue(mentions(r, "member b has not finished its bootstrap"));
        assertEquals(0, database.pollCount);
    }

    @Test
    void nodeNotRecordingOrOnAnotherEpochBlocks() {
        assertTrue(mentions(step(pair(confirmed(), new NodeReport.Recording(null, true, null, 0, null))), "member b does not record"));
        assertTrue(mentions(step(pair(confirmed(), new NodeReport.Recording("e0", true, "e0", 0, null))), "member b records another epoch"));
        assertTrue(mentions(step(pair(confirmed(), new NodeReport.Recording(EPOCH, true, "e0", 0, null))), "member b confirms another epoch"));
        assertTrue(mentions(step(pair(confirmed(), null)), "member b does not report recording"));
        assertEquals(0, database.pollCount);
    }

    @Test
    void missingCacheClusterBlocks() {
        var a = node("a", "c1", "v1", List.of("a"), confirmed(), false);
        var other = new NodeReport.CacheCluster("c2", List.of("x"));
        var report = a.report();
        var withShared = new NodeReport(report.cluster(), "a", CaptureState.RECORDING, REFRESH, "c1", report.view(),
                List.of(new NodeReport.CacheCluster("c1", List.of("a")), other), null, 0).withRecording(confirmed());
        var r = step(List.of(new NodeReports.Entry(withShared, WAKE, 1, false)));
        assertTrue(mentions(r, "cache cluster c2 does not report"), r.reasons().toString());
        clock.advance(10 * REFRESH);
        assertEquals(CloneBarrier.Phase.WAITING_FOR_MEMBERS, step(List.of(new NodeReports.Entry(withShared, clock.instant(), 1, false))).phase());
    }

    @Test
    void conflictingViewsBlock() {
        var entries = List.of(node("a", "c1", "v1", List.of("a", "b"), confirmed(), false), node("b", "c1", "v2", List.of("b"), confirmed(), false));
        var r = step(entries);
        assertEquals(CloneBarrier.Phase.WAITING_FOR_MEMBERS, r.phase());
        assertTrue(mentions(r, "views of cache cluster c1 conflict"));
    }

    @Test
    void lateJoinMustConfirmToo() {
        var fresh = new CloneBarrier(clock, new FakeDatabase());
        fresh.evaluate(EPOCH, WAKE, List.of(node("a", "c1", "v1", List.of("a"), confirmed(), false)));
        var joined = List.of(node("a", "c1", "v2", List.of("a", "b"), confirmed(), false),
                node("b", "c1", "v2", List.of("a", "b"), new NodeReport.Recording(EPOCH, true, null, 1, 100L), false));
        var r = fresh.evaluate(EPOCH, WAKE, joined);
        assertEquals(CloneBarrier.Phase.WAITING_FOR_MEMBERS, r.phase());
        assertEquals(1, r.confirmed());
        assertEquals(2, r.known());
        assertEquals(List.of("a"), List.copyOf(fresh.firstConfirmations().keySet()));
    }

    @Test
    void staleKnownMemberBlocksForever() {
        var members = List.of("a", "b");
        var entries = List.of(viewNode("a", members, confirmed()), node("b", "c1", "v1", members, confirmed(), true));
        for (int i = 0; i < 5; i++) {
            clock.advance(10 * REFRESH);
            var r = step(null, entries);
            assertEquals(CloneBarrier.Phase.WAITING_FOR_MEMBERS, r.phase());
            assertTrue(mentions(r, "member b has stopped reporting"));
        }
        assertEquals(0, database.markers.size());
    }

    @Test
    void missingKnownMemberBlocks() {
        var r = step(List.of(viewNode("a", List.of("a", "b"), confirmed())));
        assertTrue(mentions(r, "member b does not report"));
        assertEquals(2, r.known());
    }

    @Test
    void departureRecomputes() {
        var members = List.of("a", "b");
        var b = viewNode("b", members, new NodeReport.Recording(EPOCH, true, null, 1, 5L));
        var a = viewNode("a", members, confirmed());
        assertEquals(CloneBarrier.Phase.WAITING_FOR_MEMBERS, step(List.of(a, b)).phase());
        var departed = new NodeReports.Entry(b.report().asDeparture(), WAKE, 1, false);
        var r = step(List.of(a, departed));
        assertEquals(CloneBarrier.Phase.READY, r.phase());
        assertEquals(1, r.known());
    }

    @Test
    void membershipUnknownWithoutReports() {
        var r = step(List.of());
        assertNull(r.known());
        assertEquals(CloneBarrier.Phase.WAITING_FOR_MEMBERS, r.phase());
    }

    @Test
    void noViewFallbackWaitsOneRefreshIntervalFromWake() {
        var entries = List.of(node("a", null, null, List.of(), confirmed(), false));
        clock.advance(REFRESH - 1);
        var r = step(entries);
        assertEquals(CloneBarrier.Phase.WAITING_FOR_NO_VIEW_INTERVAL, r.phase());
        assertTrue(r.fallback());
        assertEquals(0, database.markers.size());
        clock.advance(1);
        assertEquals(CloneBarrier.Phase.READY, step(entries).phase());
    }

    @Test
    void sleepingNodeBlocksTheNoViewFallbackEvenAfterTheInterval() {
        var entries = List.of(node("a", null, null, List.of(), confirmed(), false), node("b", null, null, List.of(), new NodeReport.Recording(null, true, null, 0, null), false));
        clock.advance(5 * REFRESH);
        assertEquals(CloneBarrier.Phase.WAITING_FOR_MEMBERS, step(entries).phase());
    }

    @Test
    void restartCountsTheNoViewWaitFromTheControllersStart() {
        var entries = List.of(node("a", null, null, List.of(), confirmed(), false));
        clock.advance(100 * REFRESH);
        barrier = new CloneBarrier(clock, database);
        database.polls.addAll(List.of(Phase.WAITING, Phase.OPEN));
        clock.advance(REFRESH - 1);
        assertEquals(CloneBarrier.Phase.WAITING_FOR_DATABASE, step(null, entries).phase());
        assertEquals(1, database.pollCount);
        clock.advance(1);
        assertEquals(CloneBarrier.Phase.READY, step(null, entries).phase());
        assertEquals(2, database.pollCount);
    }

    @Test
    void databaseWaitShowsTimeAndOldestTransactionAndKeepsPolling() {
        database.polls.addAll(List.of(Phase.WAITING, Phase.WAITING, Phase.OPEN));
        var entries = pair(confirmed(), confirmed());
        var r = step(entries);
        assertEquals(CloneBarrier.Phase.WAITING_FOR_DATABASE, r.phase());
        assertEquals(4_000L, r.oldestTransactionMillis());
        assertEquals(0L, r.databaseWaitedMillis() - (clock.millis() - 1));
        assertEquals(CloneBarrier.Phase.WAITING_FOR_DATABASE, step(entries).phase());
        assertEquals(CloneBarrier.Phase.READY, step(entries).phase());
        assertEquals(3, database.pollCount);
    }

    @Test
    void repeatedReportsDoNotRestartTheFirstConfirmation() {
        var entries = pair(confirmed(), new NodeReport.Recording(EPOCH, true, null, 1, 1L));
        step(entries);
        var first = barrier.firstConfirmations().get("a");
        clock.advance(1_000);
        step(entries);
        assertEquals(first, barrier.firstConfirmations().get("a"));
    }

    @Test
    void unverifiedDatabaseStoresAnUnverifiedMarker() {
        database.polls.add(Phase.UNVERIFIED);
        database.markAnswers.add(Phase.UNVERIFIED);
        var r = step(pair(confirmed(), confirmed()));
        assertEquals(CloneBarrier.Phase.READY, r.phase());
        assertEquals(Boolean.FALSE, r.verified());
    }

    @Test
    void failedWriteIsNotReadyAndRetriesTheSameMarker() {
        var entries = pair(confirmed(), confirmed());
        database.markFailure = new IllegalStateException("down");
        var r = step(entries);
        assertEquals(CloneBarrier.Phase.MARKING, r.phase());
        assertFalse(r.ready());
        assertTrue(mentions(r, "marker write failed"));
        database.markFailure = null;
        assertEquals(CloneBarrier.Phase.READY, step(entries).phase());
        assertEquals(2, database.markers.size());
        assertEquals(database.markers.get(0), database.markers.get(1));
        assertEquals(1, database.pollCount);
    }

    @Test
    void refusedWriteIsReportedAndNotRetried() {
        database.markAnswers.add(Phase.REFUSED);
        var entries = pair(confirmed(), confirmed());
        assertEquals(CloneBarrier.Phase.REFUSED, step(entries).phase());
        assertEquals(CloneBarrier.Phase.REFUSED, step(entries).phase());
        assertEquals(1, database.markers.size());
    }

    @Test
    void refusedBarrierStopsWithAReason() {
        database.polls.add(Phase.REFUSED);
        var r = step(pair(confirmed(), confirmed()));
        assertEquals(CloneBarrier.Phase.REFUSED, r.phase());
        assertFalse(r.reasons().isEmpty());
        assertEquals(0, database.markers.size());
    }

    @Test
    void evidenceIsRevalidatedBeforeTheWrite() {
        var good = pair(confirmed(), confirmed());
        var bad = pair(confirmed(), new NodeReport.Recording(EPOCH, true, null, 1, 5L));
        List<List<NodeReports.Entry>> current = new ArrayList<>(List.of(good));
        Supplier<List<NodeReports.Entry>> supplier = () -> current.get(0);
        database.onPoll = () -> current.set(0, bad);
        var r = barrier.step(EPOCH, WAKE, supplier).toCompletableFuture().join();
        assertEquals(CloneBarrier.Phase.WAITING_FOR_MEMBERS, r.phase());
        assertEquals(0, database.markers.size());
        current.set(0, good);
        assertEquals(CloneBarrier.Phase.READY, barrier.step(EPOCH, WAKE, supplier).toCompletableFuture().join().phase());
        assertEquals(1, database.pollCount);
    }

    @Test
    void waitingMarkAnswerGoesBackToTheDatabaseWait() {
        database.markAnswers.addAll(List.of(Phase.WAITING, Phase.OPEN));
        var entries = pair(confirmed(), confirmed());
        assertEquals(CloneBarrier.Phase.WAITING_FOR_DATABASE, step(entries).phase());
        assertEquals(CloneBarrier.Phase.READY, step(entries).phase());
    }

    @Test
    void anAlreadyStoredMarkerIsAdoptedWithoutConfirmations() {
        var state = new CaptureRecord(CaptureState.RECORDING, 1L, null, 1L, null, EPOCH, "m", true, null, null, null, null);
        var r = barrier.adopt(EPOCH, state);
        assertEquals(CloneBarrier.Phase.READY, r.phase());
        assertEquals(Boolean.TRUE, r.verified());
        assertEquals(0, database.markers.size());
    }

    @Test
    void nothingIsReadyBeforeTheMarkIsStored() {
        var entries = pair(confirmed(), confirmed());
        assertFalse(barrier.evaluate(EPOCH, WAKE, entries).ready());
        assertEquals(CloneBarrier.Phase.WAITING_FOR_DATABASE, barrier.evaluate(EPOCH, WAKE, entries).phase());
    }

    @Test
    void aNewEpochResetsTheMarkerAndTheTracking() {
        var entries = pair(confirmed(), confirmed());
        step(entries);
        String first = database.markers.get(0);
        var next = new NodeReport.Recording("e2", true, "e2", 0, null);
        var r = barrier.step("e2", WAKE, () -> pair(next, next)).toCompletableFuture().join();
        assertTrue(r.ready());
        assertNotEquals(first, database.markers.get(1));
    }

    // R-STA-48
    @Test
    void aClusterOfTheEpochWithoutTheSourcesMarkerIsNotEligible() {
        var source = new CaptureRecord(CaptureState.RECORDING, 1L, null, 1L, null, "e1", "m1");
        assertTrue(EpochProof.notEligible(new CaptureRecord(CaptureState.RECORDING, 1L, null, 1L, null, "e1", null), source, "e1"), "cloned before the marker");
        assertTrue(EpochProof.notEligible(new CaptureRecord(CaptureState.RECORDING, 1L, null, 1L, null, "e1", "m0"), source, "e1"), "cloned from another marker");
        assertFalse(EpochProof.notEligible(new CaptureRecord(CaptureState.RECORDING, 1L, null, 1L, null, "e1", "m1"), source, "e1"), "an eligible standby");
        assertFalse(EpochProof.notEligible(source, source, "e1"), "the source itself");
        assertFalse(EpochProof.notEligible(new CaptureRecord(CaptureState.RECORDING, 1L, null, 1L, null, "e0", null), source, "e1"), "a cluster of another epoch");
        assertFalse(EpochProof.notEligible(new CaptureRecord(CaptureState.SLEEPING, 1L, null, 1L, null, "e1", null), source, "e1"), "a sleeping cluster");
        var unmarked = new CaptureRecord(CaptureState.RECORDING, 1L, null, 1L, null, "e1", null);
        assertFalse(EpochProof.notEligible(unmarked, unmarked, "e1"), "nothing is known while the source has no marker yet");
        assertFalse(EpochProof.notEligible(unmarked, null, "e1"), "nothing is known without the source's record");
    }
}
