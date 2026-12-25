// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureReport;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.proxy.common.Blocker;
import org.keycloak.switchyard.proxy.common.CacheClusterSummary;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.ObservedCapture;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.queue.TargetStats;
import org.keycloak.switchyard.proxy.routing.CutoverCheck;
import org.keycloak.switchyard.proxy.state.StateStore;
import org.keycloak.switchyard.proxy.state.Timeline;

/** The advice per state (R-STA-11, R-CAP-18, D-174). */
class AdviceTest {

    private static final Instant NOW = Instant.parse("2026-05-01T12:00:00Z");
    private static final long REFRESH = 60_000;

    private static Advice.ClusterInput cluster(boolean ready, CaptureState reported, long pending, long failed, long rejected) {
        var report = reported == null ? null : new CaptureReport(ClusterName.BLUE, new CaptureRecord(reported, 1L, null, null, null, null, null), true, 5L, REFRESH);
        var stats = new TargetStats(pending, 0, 0, failed, 0, failed, rejected, 0, 0, 0, OptionalLong.empty(), Optional.empty(), 0, 0, 0, 0, 0, false, false, null, java.util.Map.of(), null);
        return new Advice.ClusterInput(ready, new ObservedCapture(report, ready, null), stats, pending);
    }

    private static Advice.ClusterInput healthy() {
        return cluster(true, CaptureState.RECORDING, 0, 0, 0);
    }

    private static List<Advice.Step> advice(StateStore.State state, Advice.ClusterInput blue, Advice.ClusterInput green) {
        var clusters = new EnumMap<ClusterName, Advice.ClusterInput>(ClusterName.class);
        clusters.put(ClusterName.BLUE, blue);
        clusters.put(ClusterName.GREEN, green);
        return Advice.of(state, clusters, NOW);
    }

    private static StateStore.State state(Mode mode, CaptureState capture, Instant captureChangedAt, Timeline timeline) {
        return new StateStore.State(mode, capture, null, null, captureChangedAt, null, timeline);
    }

    private static StateStore.State state(Mode mode, CaptureState capture, Instant captureChangedAt) {
        return state(mode, capture, captureChangedAt, Timeline.empty());
    }

    private static Advice.Step step(List<Advice.Step> steps, StatusCode code) {
        return steps.stream().filter(s -> s.code() == code).findFirst().orElse(null);
    }

    private static List<StatusCode> codes(List<Advice.Step> steps) {
        return steps.stream().map(Advice.Step::code).toList();
    }

    @Test
    void neverSetMeansSleepingAndAdvisesToWake() {
        var steps = advice(state(Mode.BLUE, null, null), healthy(), healthy());
        assertEquals(List.of(StatusCode.WAKE), codes(steps));
        var wake = steps.get(0);
        assertTrue(wake.blockedBy().isEmpty());
        assertTrue(wake.command().contains("--data '{\"state\":\"RECORDING\"}' \"$MANAGEMENT_URL/q/switchyard/capture\""), wake.command());
        assertFalse(wake.command().contains("test-secret"));
    }

    @Test
    void sleepingAfterAnUpgradeAdvisesToPurgeAndToRemoveTheProxyAfterTheLoginTimeout() {
        Instant slept = NOW.minus(Duration.ofMinutes(5));
        var steps = advice(state(Mode.GREEN, CaptureState.SLEEPING, slept), cluster(false, null, 3, 0, 0), healthy());
        assertEquals(List.of(StatusCode.WAKE, StatusCode.PURGE_QUEUE, StatusCode.REMOVE_PROXY), codes(steps));
        var purge = step(steps, StatusCode.PURGE_QUEUE);
        assertEquals(ClusterName.BLUE, purge.cluster());
        assertTrue(purge.command().contains("{\"target\":\"BLUE\"}") && purge.command().endsWith("/q/switchyard/queue/purge\""));
        var remove = step(steps, StatusCode.REMOVE_PROXY);
        assertEquals(slept.plus(Duration.ofMinutes(30)), remove.notBefore());
        assertEquals(List.of(new Blocker(StatusCode.PENDING_BATCHES, ClusterName.BLUE)), remove.blockedBy());
        assertNull(remove.command());
    }

    @Test
    void removingTheProxyIsNotBlockedWithoutPendingBatches() {
        var steps = advice(state(Mode.GREEN, CaptureState.SLEEPING, NOW.minus(Duration.ofHours(1))), healthy(), healthy());
        assertEquals(List.of(StatusCode.WAKE, StatusCode.REMOVE_PROXY), codes(steps));
        var remove = step(steps, StatusCode.REMOVE_PROXY);
        assertTrue(remove.blockedBy().isEmpty());
        assertTrue(remove.doableAt(NOW));
    }

    @Test
    void justWokenAdvisesToCloneAfterOneRefreshIntervalAndBlocksWhileTheClusterSleeps() {
        Instant woke = NOW.minusSeconds(10);
        var state = state(Mode.BLUE, CaptureState.RECORDING, woke);
        var waiting = step(advice(state, cluster(true, CaptureState.RECORDING, 0, 0, 0), cluster(false, null, 0, 0, 0)), StatusCode.CLONE_DATABASE);
        assertEquals(ClusterName.BLUE, waiting.cluster());
        assertEquals(woke.plusMillis(REFRESH), waiting.notBefore());
        assertTrue(waiting.blockedBy().isEmpty());
        assertFalse(waiting.doableAt(NOW));
        assertNull(waiting.command());

        var asleep = step(advice(state, cluster(true, CaptureState.SLEEPING, 0, 0, 0), cluster(false, null, 0, 0, 0)), StatusCode.CLONE_DATABASE);
        assertEquals(List.of(new Blocker(StatusCode.CLUSTER_NOT_RECORDING, ClusterName.BLUE)), asleep.blockedBy());

        var unknown = step(advice(state(Mode.BLUE, CaptureState.RECORDING, null), cluster(true, CaptureState.RECORDING, 0, 0, 0),
                cluster(false, null, 0, 0, 0)), StatusCode.CLONE_DATABASE);
        assertNull(unknown.notBefore());
    }

    @Test
    void aNodeWhoseClockDiffersBlocksTheWakeAndTheSwitch() {
        var skewed = new Advice.ClusterInput(true, healthy().observed(), healthy().stats(), 0, List.of(), false, 0, true);
        var wake = step(advice(state(Mode.BLUE, CaptureState.SLEEPING, null), healthy(), skewed), StatusCode.WAKE);
        assertEquals(List.of(new Blocker(StatusCode.CLOCK_DIFFERS, ClusterName.GREEN)), wake.blockedBy());
        assertEquals("Wake Switchyard before an upgrade. Not yet: the clock of a node of GREEN differs from the proxy's.", Advice.sentence(wake, c -> 0, NOW));
        var sw = step(advice(state(Mode.BLUE, CaptureState.RECORDING, NOW.minus(Duration.ofHours(1))), healthy(), skewed), StatusCode.SWITCH);
        assertTrue(sw.blockedBy().contains(new Blocker(StatusCode.CLOCK_DIFFERS, ClusterName.GREEN)));
    }

    @Test
    void readyClusterWithoutBacklogCanBeSwitchedTo() {
        var steps = advice(state(Mode.BLUE, CaptureState.RECORDING, NOW.minus(Duration.ofHours(1))), healthy(), healthy());
        assertEquals(List.of(StatusCode.SWITCH), codes(steps));
        var sw = steps.get(0);
        assertEquals(ClusterName.GREEN, sw.cluster());
        assertTrue(sw.doableAt(NOW));
        assertEquals("curl -sS --fail-with-body -X POST -H \"Authorization: Bearer $SWITCHYARD_SECRET\" -H 'Content-Type: application/json' --data '{\"mode\":\"GREEN\"}' \"$MANAGEMENT_URL/q/switchyard/cutover\"",
                sw.command());
        assertEquals("GREEN is ready and 0 batches are pending: you can switch to GREEN.", Advice.sentence(sw, c -> 0, NOW));
    }

    @Test
    void aSwitchNamesWhatBlocksIt() {
        var state = state(Mode.BLUE, CaptureState.RECORDING, NOW.minus(Duration.ofHours(1)));
        var backlog = step(advice(state, healthy(), cluster(true, CaptureState.RECORDING, 4, 0, 0)), StatusCode.SWITCH);
        assertEquals(List.of(), backlog.blockedBy());
        var down = step(advice(state, healthy(), cluster(false, null, 0, 0, 0)), StatusCode.SWITCH);
        assertEquals(List.of(new Blocker(StatusCode.CLUSTER_NOT_READY, ClusterName.GREEN)), down.blockedBy());
        assertTrue(Advice.sentence(down, c -> 0, NOW).contains("Not yet: GREEN is not ready."));
        var asleep = step(advice(state, healthy(), cluster(true, CaptureState.SLEEPING, 0, 0, 0)), StatusCode.SWITCH);
        assertEquals(List.of(new Blocker(StatusCode.CLUSTER_NOT_RECORDING, ClusterName.GREEN)), asleep.blockedBy());
        assertTrue(Advice.sentence(asleep, c -> 0, NOW).contains("Not yet: GREEN does not record."));
        var failed = step(advice(state, healthy(), cluster(true, CaptureState.RECORDING, 0, 2, 0)), StatusCode.SWITCH);
        assertEquals(List.of(new Blocker(StatusCode.FAILED_BATCHES, ClusterName.GREEN)), failed.blockedBy());
        assertTrue(Advice.sentence(failed, c -> 0, NOW).contains("Not yet: batches for GREEN failed."));
    }

    @Test
    void sleepIsAdvisedOnlyAfterASwitchSinceTheWake() {
        Instant woke = NOW.minus(Duration.ofHours(2));
        var switched = new Timeline.Entry(NOW.minus(Duration.ofHours(1)), Timeline.Kind.MODE, "DRAINING_TO_GREEN", "GREEN", "test", null, null);
        var earlier = new Timeline.Entry(woke.minusSeconds(60), Timeline.Kind.MODE, "DRAINING_TO_GREEN", "GREEN", "test", null, null);
        var after = advice(state(Mode.GREEN, CaptureState.RECORDING, woke, new Timeline(List.of(switched), 0)), healthy(), healthy());
        var sleep = step(after, StatusCode.SLEEP);
        assertTrue(sleep.blockedBy().isEmpty());
        assertTrue(sleep.command().contains("{\"state\":\"SLEEPING\"}"));
        assertNull(step(advice(state(Mode.GREEN, CaptureState.RECORDING, woke, new Timeline(List.of(earlier), 0)), healthy(), healthy()), StatusCode.SLEEP));
        assertNull(step(advice(state(Mode.GREEN, CaptureState.RECORDING, woke), healthy(), healthy()), StatusCode.SLEEP));
    }

    @Test
    void drainingAdvisesToFinishOrReturnWithTheirBlockers() {
        var state = state(Mode.DRAINING_TO_GREEN, CaptureState.RECORDING, NOW.minus(Duration.ofHours(1)));
        var ok = advice(state, healthy(), healthy());
        assertEquals(List.of(StatusCode.FINISH_SWITCH, StatusCode.RETURN), codes(ok));
        assertEquals(ClusterName.GREEN, ok.get(0).cluster());
        assertTrue(ok.get(0).command().endsWith("--data '{\"mode\":\"GREEN\",\"drain\":\"0s\"}' \"$MANAGEMENT_URL/q/switchyard/cutover\""));
        assertEquals(ClusterName.BLUE, ok.get(1).cluster());
        assertTrue(ok.get(1).command().endsWith("--data '{\"mode\":\"BLUE\"}' \"$MANAGEMENT_URL/q/switchyard/cutover\""));
        assertTrue(ok.stream().allMatch(s -> s.blockedBy().isEmpty()));

        var queued = advice(state, cluster(true, CaptureState.RECORDING, 2, 0, 0), cluster(true, CaptureState.RECORDING, 1, 0, 0));
        assertTrue(queued.stream().allMatch(s -> s.blockedBy().isEmpty()), "the closing step waits for the queue, so the drain's end needs no refusal");
        var down = advice(state, healthy(), cluster(false, null, 0, 0, 0));
        assertEquals(List.of(new Blocker(StatusCode.CLUSTER_NOT_READY, ClusterName.GREEN)), down.get(0).blockedBy());
        assertTrue(down.get(1).blockedBy().isEmpty());
    }

    @Test
    void theClosingStepNamesWhatItWaitsFor() {
        var base = state(Mode.DRAINING_TO_GREEN, CaptureState.RECORDING, NOW.minus(Duration.ofHours(1)));
        var draining = new StateStore.State(base.mode(), base.capture(), base.changedAt(), base.changedBy(), base.captureChangedAt(), NOW.plusSeconds(30), base.timeline());
        var finish = step(advice(draining, healthy(), healthy()), StatusCode.FINISH_SWITCH);
        assertTrue(finish.command().contains("{\"mode\":\"GREEN\",\"drain\":\"0s\"}"));
        assertTrue(Advice.sentence(finish, c -> 0, NOW).contains("\"drain\": \"0s\""));

        var closing = new StateStore.State(base.mode(), base.capture(), base.changedAt(), base.changedBy(), base.captureChangedAt(), NOW.minusSeconds(1), base.timeline());
        var busy = withRequests(healthy(), 2);
        var waiting = step(advice(closing, busy, cluster(true, CaptureState.RECORDING, 3, 0, 0)), StatusCode.FINISH_SWITCH);
        assertNull(waiting.command());
        assertEquals(List.of(new Blocker(StatusCode.REQUESTS_IN_FLIGHT, ClusterName.BLUE), new Blocker(StatusCode.PENDING_BATCHES, ClusterName.GREEN)),
                waiting.blockedBy());
        assertEquals("The drain ended and the switch to GREEN finishes by itself once the requests in flight and the queued batches are done."
                + " Not yet: requests are in flight to BLUE, 3 batches are queued for GREEN.", Advice.sentence(waiting, c -> 3, NOW));
        assertTrue(step(advice(closing, healthy(), healthy()), StatusCode.FINISH_SWITCH).blockedBy().isEmpty());
    }

    private static Advice.ClusterInput withRequests(Advice.ClusterInput input, long requests) {
        return new Advice.ClusterInput(input.ready(), input.observed(), input.stats(), input.backlog(), input.nodes(), input.versionMismatch(), requests);
    }

    @Test
    void failedOrRejectedBatchesAdviseToResyncFirst() {
        var steps = advice(state(Mode.BLUE, CaptureState.RECORDING, NOW.minus(Duration.ofHours(1))), cluster(true, CaptureState.RECORDING, 0, 0, 1), healthy());
        assertEquals(StatusCode.RESYNC, steps.get(0).code());
        assertEquals(ClusterName.BLUE, steps.get(0).cluster());
        assertEquals(Advice.STATUS_COMMAND, steps.get(0).command());
        assertTrue(Advice.sentence(steps.get(0), c -> 0, NOW).contains("/q/switchyard/status"));
        var failed = advice(state(Mode.BLUE, CaptureState.RECORDING, null), healthy(), cluster(true, CaptureState.RECORDING, 0, 1, 0));
        assertEquals(ClusterName.GREEN, failed.get(0).cluster());
    }

    // D-283
    @Test
    void clearedFailedBatchesNoLongerAdviseAResyncOrBlockTheSwitch() {
        var stats = new TargetStats(0, 0, 0, 7, 0, 0, 0, 0, 0, 0, OptionalLong.empty(), Optional.empty(), 0, 0, 0, 0, 0, false, false, null, java.util.Map.of(), null);
        var cleared = new Advice.ClusterInput(true, healthy().observed(), stats, 0);
        var state = state(Mode.BLUE, CaptureState.RECORDING, null);
        assertTrue(advice(state, healthy(), cleared).stream().noneMatch(s -> s.code() == StatusCode.RESYNC));
        assertTrue(step(advice(state, healthy(), cleared), StatusCode.SWITCH).blockedBy().isEmpty());
        var omittedOnly = new TargetStats(0, 0, 0, 107, 7, 7, 0, 0, 0, 0, OptionalLong.empty(), Optional.empty(), 0, 0, 0, 0, 0, false, false, null, java.util.Map.of(), null);
        var open = new Advice.ClusterInput(true, healthy().observed(), omittedOnly, 0);
        assertEquals(ClusterName.GREEN, advice(state, healthy(), open).get(0).cluster());
        assertEquals(List.of(new Blocker(StatusCode.FAILED_BATCHES, ClusterName.GREEN)), step(advice(state, healthy(), open), StatusCode.SWITCH).blockedBy());
    }

    @Test
    void wakingWhileDrainingIsBlocked() {
        var steps = advice(state(Mode.DRAINING_TO_BLUE, CaptureState.SLEEPING, NOW.minusSeconds(1)), healthy(), healthy());
        assertEquals(List.of(StatusCode.WAKE), codes(steps));
        assertEquals(List.of(new Blocker(StatusCode.CAPTURE_CHANGE_WHILE_DRAINING, null)), steps.get(0).blockedBy());
        assertTrue(Advice.sentence(steps.get(0), c -> 0, NOW).contains("Not yet: a switch is draining."));
    }

    @Test
    void theFirstBlockerOfAStepIsWhatTheCutoverRefusesWith() {
        var states = List.of(
                state(Mode.BLUE, CaptureState.RECORDING, null),
                state(Mode.GREEN, CaptureState.RECORDING, null),
                state(Mode.DRAINING_TO_GREEN, CaptureState.RECORDING, null));
        var variants = List.of(healthy(), cluster(false, null, 0, 0, 0), cluster(true, CaptureState.SLEEPING, 0, 0, 0), cluster(true, CaptureState.RECORDING, 3, 0, 0));
        for (var state : states) {
            for (var blue : variants) {
                for (var green : variants) {
                    var clusters = new EnumMap<ClusterName, Advice.ClusterInput>(ClusterName.class);
                    clusters.put(ClusterName.BLUE, blue);
                    clusters.put(ClusterName.GREEN, green);
                    for (var step : Advice.of(state, clusters, NOW)) {
                        if (step.code() != StatusCode.SWITCH && step.code() != StatusCode.FINISH_SWITCH && step.code() != StatusCode.RETURN) {
                            continue;
                        }
                        Mode requested = Mode.valueOf(step.cluster().name());
                        var refusals = CutoverCheck.refusals(state.mode(), requested, c -> clusters.get(c).ready(), c -> clusters.get(c).observed(),
                                c -> clusters.get(c).nodes());
                        assertEquals(refusals.isEmpty() ? null : refusals.get(0), step.blockedBy().isEmpty() ? null : step.blockedBy().get(0));
                    }
                }
            }
        }
    }

    private static CacheClusterSummary nodes(boolean viewed, int recording, List<String> notReporting, boolean split) {
        var views = viewed ? List.of(new CacheClusterSummary.View("v1", List.of("n1"), List.of("n1"))) : List.<CacheClusterSummary.View>of();
        return new CacheClusterSummary("ISPN", recording + notReporting.size(), recording, split, true, views, notReporting, List.of());
    }

    private static Advice.ClusterInput withNodes(Advice.ClusterInput input, CacheClusterSummary... nodes) {
        return new Advice.ClusterInput(input.ready(), input.observed(), input.stats(), input.backlog(), List.of(nodes));
    }

    @Test
    void withViewsTheCloneWaitsForAllNodesInsteadOfAnInterval() {
        var state = state(Mode.BLUE, CaptureState.RECORDING, NOW.minusSeconds(10));
        var green = cluster(false, null, 0, 0, 0);

        var partial = step(advice(state, withNodes(healthy(), nodes(true, 1, List.of("n2"), false)), green), StatusCode.CLONE_DATABASE);
        assertNull(partial.notBefore());
        assertEquals(List.of(new Blocker(StatusCode.NODE_NOT_RECORDING, ClusterName.BLUE)), partial.blockedBy());
        assertEquals("Clone the database of BLUE and start GREEN on the clone, once all nodes of BLUE record. Not yet: not all nodes of BLUE record.",
                Advice.sentence(partial, c -> 0, NOW));

        var all = step(advice(state, withNodes(healthy(), nodes(true, 2, List.of(), false)), green), StatusCode.CLONE_DATABASE);
        assertTrue(all.blockedBy().isEmpty() && all.doableAt(NOW));

        var split = step(advice(state, withNodes(healthy(), nodes(true, 2, List.of(), true)), green), StatusCode.CLONE_DATABASE);
        assertEquals(List.of(new Blocker(StatusCode.SPLIT_VIEW, ClusterName.BLUE)), split.blockedBy());
        assertTrue(Advice.sentence(split, c -> 0, NOW).endsWith("Not yet: the cache cluster of BLUE is split."));

        var noViews = step(advice(state, withNodes(healthy(), nodes(false, 1, List.of(), false)), green), StatusCode.CLONE_DATABASE);
        assertEquals(NOW.minusSeconds(10).plusMillis(REFRESH), noViews.notBefore());
        assertTrue(Advice.sentence(noViews, c -> 0, NOW).contains("once one capture refresh interval has passed since the wake."));
    }

    @Test
    void cloningGreenNamesBlueAsTheClusterToStartAndGreenAsTheRecordingSource() {
        var clone = step(advice(state(Mode.GREEN, CaptureState.RECORDING, null), cluster(false, null, 0, 0, 0), healthy()), StatusCode.CLONE_DATABASE);
        assertEquals("Clone the database of GREEN and start BLUE on the clone, once all nodes of GREEN record.", Advice.sentence(clone, c -> 0, NOW));
    }

    @Test
    void aSplitCacheClusterOfEitherClusterBlocksTheSwitchAdviceOnly() {
        var state = state(Mode.BLUE, CaptureState.RECORDING, NOW.minus(Duration.ofHours(1)));
        var sw = step(advice(state, healthy(), withNodes(healthy(), nodes(true, 2, List.of(), true))), StatusCode.SWITCH);
        assertEquals(List.of(new Blocker(StatusCode.SPLIT_VIEW, ClusterName.GREEN)), sw.blockedBy());
        var blueSplit = step(advice(state, withNodes(healthy(), nodes(true, 2, List.of(), true)), healthy()), StatusCode.SWITCH);
        assertEquals(List.of(new Blocker(StatusCode.SPLIT_VIEW, ClusterName.BLUE)), blueSplit.blockedBy());
        assertEquals(List.of(), CutoverCheck.refusals(Mode.BLUE, Mode.GREEN, c -> true, c -> healthy().observed(),
                c -> List.of(nodes(true, 2, List.of(), true))));
    }

    private static ObservedCapture withOutbox(OutboxSummary outbox) {
        var report = new CaptureReport(ClusterName.BLUE, new CaptureRecord(CaptureState.RECORDING, 1L, null, null, null, null, null), true, 5L, REFRESH, outbox);
        return new ObservedCapture(report, true, null);
    }

    @Test
    void aDirectRouteOffersTheCutoverThatPerformsItsOwnHandover() {
        var report = new CaptureReport(ClusterName.BLUE, new CaptureRecord(CaptureState.RECORDING, 1L, CaptureRoute.DIRECT, null, null, null, null), true, 5L, REFRESH);
        var direct = new Advice.ClusterInput(true, new ObservedCapture(report, true, null), healthy().stats(), 0);
        for (Mode mode : List.of(Mode.BLUE, Mode.GREEN)) {
            var state = new StateStore.State(mode, CaptureState.RECORDING, null, null, NOW, null, Timeline.empty(), true, CaptureRoute.DIRECT);
            var offered = step(advice(state, direct, direct), StatusCode.SWITCH);
            assertTrue(offered.blockedBy().isEmpty(), offered.toString());
            assertTrue(Advice.sentence(offered, c -> 0, NOW).contains("you can switch to " + offered.cluster()), offered.toString());

            var failed = new Advice.ClusterInput(false, new ObservedCapture(report, false, "down"), healthy().stats(), 0);
            assertTrue(step(advice(state, direct, failed), StatusCode.SWITCH).blockedBy()
                    .contains(new Blocker(StatusCode.CLUSTER_NOT_READY, ClusterName.GREEN)));
            var mismatch = new Advice.ClusterInput(true, direct.observed(), healthy().stats(), 0, List.of(), true);
            assertEquals(List.of(new Blocker(StatusCode.VERSION_MISMATCH, ClusterName.GREEN)),
                    step(advice(state, direct, mismatch), StatusCode.SWITCH).blockedBy());
        }

        var waiting = step(advice(state(Mode.BLUE, CaptureState.RECORDING, NOW), direct, direct), StatusCode.SWITCH);
        assertEquals(List.of(new Blocker(StatusCode.ROUTE_NOT_PROXY, ClusterName.BLUE), new Blocker(StatusCode.ROUTE_NOT_PROXY, ClusterName.GREEN)), waiting.blockedBy());
        assertEquals("Switch to GREEN. Not yet: BLUE has not switched to proxy replication yet, GREEN has not switched to proxy replication yet.",
                Advice.sentence(waiting, c -> 0, NOW));
    }

    // R-PRX-156, R-PRX-159, R-PRX-162
    @Test
    void anOutboxWithEntriesBlocksNothingButABacklogAboveTheLimitADeadLetterAndAnUnsettledClosingStepDo() {
        var dead = withOutbox(new OutboxSummary(2, 1, 1L));
        assertEquals(List.of(), CutoverCheck.refusals(Mode.BLUE, Mode.GREEN, c -> true, c -> dead, c -> List.of()));
        assertEquals(List.of(new Blocker(StatusCode.BACKLOG_TOO_LARGE, ClusterName.GREEN)),
                CutoverCheck.refusals(Mode.BLUE, Mode.GREEN, c -> true, c -> dead, c -> List.of(), c -> null, c -> c == ClusterName.GREEN));
        var large = new Advice.ClusterInput(true, dead, healthy().stats(), 0, List.of(), false, 0, false, true);
        var blocked = step(advice(state(Mode.BLUE, CaptureState.RECORDING, null), healthy(), large), StatusCode.SWITCH);
        assertEquals(List.of(new Blocker(StatusCode.BACKLOG_TOO_LARGE, ClusterName.GREEN), new Blocker(StatusCode.OUTBOX_DEAD_LETTERS, ClusterName.GREEN)), blocked.blockedBy());
        assertTrue(Advice.sentence(blocked, c -> 0, NOW).contains("the outbox of GREEN holds more entries than switchyard.drain.max-backlog"));

        var base = state(Mode.DRAINING_TO_GREEN, CaptureState.RECORDING, NOW.minus(Duration.ofHours(1)));
        var closing = new StateStore.State(base.mode(), base.capture(), base.changedAt(), base.changedBy(), base.captureChangedAt(), NOW.minusSeconds(1), base.timeline());
        var blue = new Advice.ClusterInput(true, dead, healthy().stats(), 0);
        assertEquals(List.of(), step(advice(closing, blue, healthy()), StatusCode.FINISH_SWITCH).blockedBy());
        var waiting = step(Advice.of(closing, clusters(blue, healthy()), NOW, new Advice.ControllerInput(false, 0, 0, 0, null, true)), StatusCode.FINISH_SWITCH);
        assertEquals(List.of(new Blocker(StatusCode.OUTBOX_UNSETTLED, ClusterName.BLUE)), waiting.blockedBy());
        assertTrue(Advice.sentence(waiting, c -> 0, NOW).contains("Not yet: the controller has not accepted every outbox entry of BLUE."));
    }

    @Test
    void aCutoverIsRefusedWhileAMemberDoesNotRecordOrReport() {
        var refusals = CutoverCheck.refusals(Mode.BLUE, Mode.GREEN, c -> true, c -> healthy().observed(),
                c -> c == ClusterName.GREEN ? List.of(nodes(true, 1, List.of("n2"), false)) : List.of(nodes(true, 1, List.of(), false)));
        assertEquals(List.of(new Blocker(StatusCode.NODE_NOT_RECORDING, ClusterName.GREEN)), refusals);
        assertEquals(List.of(), CutoverCheck.refusals(Mode.BLUE, Mode.GREEN, c -> true, c -> healthy().observed(), c -> List.of()));
        assertEquals(List.of(), CutoverCheck.refusals(Mode.DRAINING_TO_GREEN, Mode.BLUE, c -> true, c -> healthy().observed(),
                c -> List.of(nodes(true, 1, List.of("n2"), false))));
    }

    @Test
    void aPendingStartOffersCancellingAndBlocksAnotherWakeUntilTheProxiesApplied() {
        var controller = new Advice.ControllerInput(true, 2, 0, 0, null, false);
        var steps = Advice.of(state(Mode.BLUE, CaptureState.SLEEPING, null), clusters(healthy(), healthy()), NOW, controller);

        assertEquals(List.of(StatusCode.CANCEL_WAKE, StatusCode.WAKE), codes(steps));
        var cancel = step(steps, StatusCode.CANCEL_WAKE);
        assertTrue(cancel.blockedBy().isEmpty());
        assertTrue(cancel.command().contains("{\"state\":\"SLEEPING\"}"), cancel.command());
        assertEquals(List.of(new Blocker(StatusCode.PROXY_NOT_APPLIED, null)), step(steps, StatusCode.WAKE).blockedBy());
        assertTrue(Advice.sentence(step(steps, StatusCode.WAKE), c -> 0, NOW).contains("Not yet: known proxies have not applied the latest state."));
        assertFalse(Advice.sentence(cancel, c -> 0, NOW).contains("Not yet"));
    }

    @Test
    void aReturnNotAppliedByEveryProxyBlocksSleepAndAnUnrelatedProxyChangesNothing() {
        Instant woke = NOW.minus(Duration.ofHours(2));
        var switched = new Timeline.Entry(NOW.minus(Duration.ofHours(1)), Timeline.Kind.MODE, "DRAINING_TO_GREEN", "GREEN", "test", null, null);
        var state = state(Mode.GREEN, CaptureState.RECORDING, woke, new Timeline(List.of(switched), 0));

        var waiting = step(Advice.of(state, clusters(healthy(), healthy()), NOW, new Advice.ControllerInput(false, 0, 1, 0, null, false)), StatusCode.SLEEP);
        assertEquals(List.of(new Blocker(StatusCode.PROXY_NOT_APPLIED, null)), waiting.blockedBy());
        assertTrue(waiting.command().contains("{\"state\":\"SLEEPING\"}"), "the controller still refuses it, the blocker says why");

        var quiet = Advice.of(state, clusters(healthy(), healthy()), NOW, new Advice.ControllerInput(false, 0, 0, 0, null, false));
        assertEquals(codes(advice(state, healthy(), healthy())), codes(quiet));
        assertTrue(step(quiet, StatusCode.SLEEP).blockedBy().isEmpty());
    }

    @Test
    void aProxyThatLostContactAndDelaysAStepIsToBeCheckedAndFencedFirstNeverAssumedStopped() {
        var steps = Advice.of(state(Mode.BLUE, CaptureState.RECORDING, null), clusters(healthy(), healthy()), NOW, new Advice.ControllerInput(false, 0, 1, 1, null, false));

        var check = step(steps, StatusCode.CHECK_PROXY);
        assertEquals(StatusCode.CHECK_PROXY, steps.get(steps.size() - 1).code());
        assertNull(check.command());
        assertTrue(check.blockedBy().isEmpty());
        String sentence = Advice.sentence(check, c -> 0, NOW);
        assertTrue(sentence.contains("fence it outside Switchyard"), sentence);
        assertTrue(sentence.contains("a timeout does not show that it stopped"), sentence);
        assertNull(step(Advice.of(state(Mode.BLUE, CaptureState.RECORDING, null), clusters(healthy(), healthy()), NOW, new Advice.ControllerInput(false, 0, 0, 0, null, false)),
                StatusCode.CHECK_PROXY));
    }

    private static Advice.ClusterInput reported(OutboxSummary outbox, boolean backlogTooLarge) {
        return new Advice.ClusterInput(true, withOutbox(outbox), healthy().stats(), 0, List.of(), false, 0, false, backlogTooLarge);
    }

    // R-STA-48
    @Test
    void aStandbyClonedBeforeTheMarkerBlocksTheNextSwitchAndTheRequestForcedOrNot() {
        var h = healthy();
        var ineligible = new Advice.ClusterInput(true, h.observed(), h.stats(), 0, List.of(), false, 0, false, false, false, true);
        var next = next(state(Mode.BLUE, CaptureState.RECORDING, null), h, ineligible);
        assertEquals(Advice.Readiness.BLOCKED, next.readiness());
        assertEquals(List.of(new Blocker(StatusCode.STANDBY_NOT_ELIGIBLE, ClusterName.GREEN)), next.blockedBy());
        var blocked = step(advice(state(Mode.BLUE, CaptureState.RECORDING, null), h, ineligible), StatusCode.SWITCH);
        assertTrue(Advice.sentence(blocked, c -> 0, NOW).contains("GREEN was cloned before Switchyard marked the database ready to clone; rebuild it from a new clone"));
        assertEquals(List.of(new Blocker(StatusCode.STANDBY_NOT_ELIGIBLE, ClusterName.GREEN)), CutoverCheck.refusals(Mode.BLUE, Mode.GREEN, c -> true,
                c -> h.observed(), c -> List.of(), c -> null, c -> false, c -> c == ClusterName.GREEN));
        assertEquals(List.of(), next(state(Mode.BLUE, CaptureState.RECORDING, null), h, h).blockedBy(), "an eligible standby blocks nothing");
    }

    private static Advice.NextSwitch next(StateStore.State state, Advice.ClusterInput blue, Advice.ClusterInput green) {
        var clusters = clusters(blue, green);
        return Advice.nextSwitch(state, clusters, Advice.of(state, clusters, NOW));
    }

    // R-STA-44: the same prerequisites as the switch, never readiness from missing evidence
    @Test
    void theNextSwitchIsReadyOnlyFromFreshEvidenceAndTellsCatchingUpFromBlocked() {
        var recording = state(Mode.BLUE, CaptureState.RECORDING, NOW.minus(Duration.ofHours(1)));
        var empty = reported(OutboxSummary.EMPTY, false);
        assertEquals(new Advice.NextSwitch(Advice.SwitchKind.CUTOVER, ClusterName.BLUE, ClusterName.GREEN, Advice.Readiness.READY, List.of()),
                next(recording, empty, empty));

        assertEquals(Advice.Readiness.UNKNOWN, next(recording, empty, healthy()).readiness());

        var large = next(recording, empty, reported(new OutboxSummary(5, 0, 1L), true));
        assertEquals(Advice.Readiness.CATCHING_UP, large.readiness());
        assertEquals(List.of(new Blocker(StatusCode.BACKLOG_TOO_LARGE, ClusterName.GREEN)), large.blockedBy());

        var dead = next(recording, reported(new OutboxSummary(0, 1, 1L), false), empty);
        assertEquals(Advice.Readiness.BLOCKED, dead.readiness());
        assertEquals(List.of(new Blocker(StatusCode.OUTBOX_DEAD_LETTERS, ClusterName.BLUE)), dead.blockedBy());

        var failed = new Advice.ClusterInput(true, withOutbox(OutboxSummary.EMPTY), cluster(true, CaptureState.RECORDING, 0, 1, 0).stats(), 0);
        assertEquals(Advice.Readiness.BLOCKED, next(recording, empty, failed).readiness());

        var stale = new Advice.ClusterInput(true, new ObservedCapture(withOutbox(OutboxSummary.EMPTY).report(), false, "down"), healthy().stats(), 0);
        assertEquals(Advice.Readiness.BLOCKED, next(recording, empty, stale).readiness());
    }

    // R-STA-44
    @Test
    void theNextSwitchIsARollbackAfterASwitchAndInProgressWhileDraining() {
        Instant woke = NOW.minus(Duration.ofHours(2));
        var empty = reported(OutboxSummary.EMPTY, false);
        var switched = new Timeline(List.of(new Timeline.Entry(NOW.minus(Duration.ofHours(1)), Timeline.Kind.MODE, "BLUE", "DRAINING_TO_GREEN", "test", null, null),
                new Timeline.Entry(NOW.minus(Duration.ofMinutes(50)), Timeline.Kind.MODE, "DRAINING_TO_GREEN", "GREEN", "test", null, null)), 0);
        assertEquals(new Advice.NextSwitch(Advice.SwitchKind.ROLLBACK, ClusterName.GREEN, ClusterName.BLUE, Advice.Readiness.READY, List.of()),
                next(state(Mode.GREEN, CaptureState.RECORDING, woke, switched), empty, empty));
        assertEquals(Advice.SwitchKind.CUTOVER, next(state(Mode.GREEN, CaptureState.RECORDING, NOW, switched), empty, empty).kind());

        var draining = next(state(Mode.DRAINING_TO_GREEN, CaptureState.RECORDING, woke), empty, empty);
        assertEquals(new Advice.NextSwitch(Advice.SwitchKind.CUTOVER, ClusterName.BLUE, ClusterName.GREEN, Advice.Readiness.IN_PROGRESS, List.of()), draining);
        var back = new Timeline(List.of(new Timeline.Entry(NOW.minus(Duration.ofHours(1)), Timeline.Kind.MODE, "DRAINING_TO_GREEN", "GREEN", "test", null, null)), 0);
        assertEquals(Advice.SwitchKind.ROLLBACK, next(state(Mode.DRAINING_TO_BLUE, CaptureState.RECORDING, woke, back), empty, empty).kind());

        var asleep = next(state(Mode.BLUE, CaptureState.SLEEPING, null), empty, empty);
        assertEquals(Advice.Readiness.BLOCKED, asleep.readiness());
        assertTrue(asleep.blockedBy().contains(new Blocker(StatusCode.CLUSTER_NOT_RECORDING, ClusterName.BLUE)), asleep.toString());
    }

    private static EnumMap<ClusterName, Advice.ClusterInput> clusters(Advice.ClusterInput blue, Advice.ClusterInput green) {
        var clusters = new EnumMap<ClusterName, Advice.ClusterInput>(ClusterName.class);
        clusters.put(ClusterName.BLUE, blue);
        clusters.put(ClusterName.GREEN, green);
        return clusters;
    }
}
