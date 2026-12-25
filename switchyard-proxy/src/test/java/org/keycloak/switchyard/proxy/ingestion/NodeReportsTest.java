// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.common.ObligationCounts;
import org.keycloak.switchyard.proxy.common.CacheClusterSummary;

/** The node reports and their endpoint (R-CAP-12, R-CAP-15, D-171). */
@QuarkusTest
class NodeReportsTest {

    static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");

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
    }

    private static NodeReport report(ClusterName cluster, String node, long sentAt, CaptureState state) {
        return new NodeReport(cluster, node, state, 1000L, "kc", new NodeReport.View("v1", List.of(node)), List.of(),
                new NodeReport.Facts("1.0.0", "26.6.4", "key", 300L, Map.of(), List.of()), sentAt);
    }

    private final MutableClock clock = new MutableClock();
    private final NodeReports unit = new NodeReports(clock);

    @Test
    void storesAndReplacesPerNode() {
        unit.put(report(ClusterName.BLUE, "n1", 10, CaptureState.SLEEPING));
        unit.put(report(ClusterName.BLUE, "n2", 10, CaptureState.SLEEPING));
        clock.now = clock.now.plusSeconds(1);
        unit.put(report(ClusterName.BLUE, "n1", 20, CaptureState.RECORDING));

        var entries = unit.reports(ClusterName.BLUE);
        assertEquals(2, entries.size());
        assertEquals(CaptureState.RECORDING, entries.get(0).report().captureState());
        assertEquals(clock.now, entries.get(0).receivedAt());
        assertEquals(CaptureState.SLEEPING, entries.get(1).report().captureState());
    }

    @Test
    void ignoresAnOlderReport() {
        unit.put(report(ClusterName.BLUE, "n1", 20, CaptureState.RECORDING));
        unit.put(report(ClusterName.BLUE, "n1", 10, CaptureState.SLEEPING));

        assertEquals(CaptureState.RECORDING, unit.reports(ClusterName.BLUE).get(0).report().captureState());
    }

    @Test
    void separatesClusters() {
        unit.put(report(ClusterName.BLUE, "n1", 10, CaptureState.RECORDING));
        unit.put(report(ClusterName.GREEN, "n1", 10, CaptureState.SLEEPING));

        assertEquals(1, unit.reports(ClusterName.BLUE).size());
        assertEquals(CaptureState.SLEEPING, unit.reports(ClusterName.GREEN).get(0).report().captureState());
    }

    @Test
    void nodeIsSilentAfterTwoRefreshIntervals() {
        unit.put(report(ClusterName.BLUE, "n1", 10, CaptureState.RECORDING));

        clock.now = clock.now.plus(2000, ChronoUnit.MILLIS);
        assertFalse(unit.reports(ClusterName.BLUE).get(0).silent());
        clock.now = clock.now.plus(1, ChronoUnit.MILLIS);
        assertTrue(unit.reports(ClusterName.BLUE).get(0).silent());

        unit.put(report(ClusterName.BLUE, "n1", 20, CaptureState.RECORDING));
        assertFalse(unit.reports(ClusterName.BLUE).get(0).silent());
    }

    private static NodeReport viewed(String node, String cache, String viewId, List<String> members, CaptureState state, List<NodeReport.CacheCluster> shared) {
        return new NodeReport(ClusterName.BLUE, node, state, 1000L, cache, new NodeReport.View(viewId, members), shared,
                new NodeReport.Facts("1.0.0", "26.6.4", "key", 300L, Map.of(), List.of()), 1);
    }

    @Test
    void summaryCountsRecordingOtherStateAndNotReportingMembers() {
        var members = List.of("n1", "n2", "n3");
        unit.put(viewed("n1", "kc", "v1", members, CaptureState.RECORDING, List.of()));
        unit.put(viewed("n2", "kc", "v1", members, CaptureState.SLEEPING, List.of()));

        var summary = unit.summary(ClusterName.BLUE).get(0);
        assertEquals("kc", summary.name());
        assertEquals(3, summary.members());
        assertEquals(1, summary.recording());
        assertEquals(List.of("n3"), summary.notReporting());
        assertEquals(List.of("n2"), summary.otherState());
        assertTrue(summary.reporting());
        assertFalse(summary.split());
        assertEquals(List.of(new CacheClusterSummary.View("v1", members, List.of("n1", "n2"))), summary.views());
        assertTrue(unit.summary(ClusterName.GREEN).isEmpty());
    }

    @Test
    void summaryShowsDifferentViewsOfOneCacheClusterAsSplit() {
        unit.put(viewed("n1", "kc", "v1", List.of("n1"), CaptureState.RECORDING, List.of()));
        unit.put(viewed("n2", "kc", "v2", List.of("n2"), CaptureState.RECORDING, List.of()));
        unit.put(viewed("m1", "other", "w1", List.of("m1"), CaptureState.RECORDING, List.of()));

        var summaries = unit.summary(ClusterName.BLUE);
        assertEquals(List.of("kc", "other"), summaries.stream().map(CacheClusterSummary::name).toList());
        assertTrue(summaries.get(0).split());
        assertEquals(2, summaries.get(0).views().size());
        assertFalse(summaries.get(1).split());
    }

    @Test
    void aNodeOutsideEveryLiveViewIsEvictedButAMemberStaysAsNotReporting() {
        unit.put(viewed("n1", "kc", "v1", List.of("n1", "n2", "gone"), CaptureState.RECORDING, List.of()));
        unit.put(viewed("n2", "kc", "v1", List.of("n1", "n2", "gone"), CaptureState.RECORDING, List.of()));
        unit.put(viewed("gone", "kc", "v1", List.of("n1", "n2", "gone"), CaptureState.RECORDING, List.of()));
        unit.put(viewed("left", "kc", "v1", List.of("n1", "n2", "left"), CaptureState.RECORDING, List.of()));
        clock.now = clock.now.plusMillis(1500);
        unit.put(viewed("n1", "kc", "v2", List.of("n1", "n2", "gone"), CaptureState.RECORDING, List.of()));
        unit.put(viewed("n2", "kc", "v2", List.of("n1", "n2", "gone"), CaptureState.RECORDING, List.of()));
        clock.now = clock.now.plusMillis(1500);
        unit.put(viewed("n1", "kc", "v2", List.of("n1", "n2", "gone"), CaptureState.RECORDING, List.of()));
        unit.put(viewed("n2", "kc", "v2", List.of("n1", "n2", "gone"), CaptureState.RECORDING, List.of()));

        var summary = unit.summary(ClusterName.BLUE).get(0);
        assertEquals(List.of("gone"), summary.notReporting());
        assertEquals(List.of("gone", "n1", "n2"), unit.reports(ClusterName.BLUE).stream().map(e -> e.report().nodeName()).toList());
    }

    @Test
    void aSilentCacheClusterStaysUnlessTheDatabaseNoLongerListsIt() {
        var shared = List.of(new NodeReport.CacheCluster("kc", List.of("n1")), new NodeReport.CacheCluster("old", List.of("o1")));
        unit.put(viewed("n1", "kc", "v1", List.of("n1"), CaptureState.RECORDING, shared));
        unit.put(viewed("o1", "old", "w1", List.of("o1"), CaptureState.RECORDING, List.of()));
        clock.now = clock.now.plusMillis(1500);
        unit.put(viewed("n1", "kc", "v1", List.of("n1"), CaptureState.RECORDING, shared));
        clock.now = clock.now.plusMillis(1500);

        var old = unit.summary(ClusterName.BLUE).get(1);
        assertEquals("old", old.name());
        assertFalse(old.reporting());
        assertEquals(List.of("o1"), old.notReporting());

        unit.put(viewed("n1", "kc", "v1", List.of("n1"), CaptureState.RECORDING, List.of(new NodeReport.CacheCluster("kc", List.of("n1")))));
        assertEquals(List.of("kc"), unit.summary(ClusterName.BLUE).stream().map(CacheClusterSummary::name).toList());
        assertEquals(1, unit.reports(ClusterName.BLUE).size());
    }

    @Test
    void aSilentNodeWithoutACacheClusterIsEvictedOnceAnotherNodeOfTheClusterReports() {
        unit.put(viewed("before-restart", null, null, List.of("before-restart"), CaptureState.RECORDING, List.of()));
        clock.now = clock.now.plusMillis(2500);
        assertEquals(List.of("before-restart"), unit.summary(ClusterName.BLUE).get(0).notReporting());

        unit.put(viewed("after-restart", null, null, List.of("after-restart"), CaptureState.RECORDING, List.of()));
        var summaries = unit.summary(ClusterName.BLUE);
        assertEquals(1, summaries.size());
        assertEquals(1, summaries.get(0).recording());
        assertEquals(List.of("after-restart"), unit.reports(ClusterName.BLUE).stream().map(e -> e.report().nodeName()).toList());
    }

    @Test
    void aNodeRestartedUnderANewNameIsRemovedByTheNextReportWithoutASummary() {
        unit.put(viewed("pod-1", "kc", "v1", List.of("pod-1", "pod-2"), CaptureState.RECORDING, List.of()));
        unit.put(viewed("pod-2", "kc", "v1", List.of("pod-1", "pod-2"), CaptureState.RECORDING, List.of()));
        clock.now = clock.now.plusMillis(1500);
        unit.put(viewed("pod-2", "kc", "v1", List.of("pod-1", "pod-2"), CaptureState.RECORDING, List.of()));
        clock.now = clock.now.plusMillis(1500);
        unit.put(viewed("pod-2", "kc", "v2", List.of("pod-2", "pod-3"), CaptureState.RECORDING, List.of()));
        unit.put(viewed("pod-3", "kc", "v2", List.of("pod-2", "pod-3"), CaptureState.RECORDING, List.of()));

        assertEquals(List.of("pod-2", "pod-3"), unit.reports(ClusterName.BLUE).stream().map(e -> e.report().nodeName()).toList());
    }

    @Test
    void summaryChangesNoReportAndReturnsTheSameTwice() {
        unit.put(viewed("before-restart", null, null, List.of("before-restart"), CaptureState.RECORDING, List.of()));
        unit.put(viewed("left", "kc", "v1", List.of("n1"), CaptureState.RECORDING, List.of()));
        unit.put(viewed("n1", "kc", "v1", List.of("n1"), CaptureState.RECORDING, List.of()));
        clock.now = clock.now.plusMillis(1500);
        unit.put(viewed("n1", "kc", "v1", List.of("n1"), CaptureState.RECORDING, List.of()));
        clock.now = clock.now.plusMillis(1500);
        var before = unit.reports(ClusterName.BLUE);

        var first = unit.summary(ClusterName.BLUE);
        assertEquals(before, unit.reports(ClusterName.BLUE));
        assertEquals(first, unit.summary(ClusterName.BLUE));
        assertEquals(before, unit.reports(ClusterName.BLUE));
        assertEquals(List.of("kc"), first.stream().map(CacheClusterSummary::name).toList());
    }

    @Test
    void aCacheClusterOfTheDatabaseWithoutAReportIsNeverReported() {
        unit.put(viewed("n1", "kc", "v1", List.of("n1"), CaptureState.RECORDING,
                List.of(new NodeReport.CacheCluster("kc", List.of("n1")), new NodeReport.CacheCluster("silent", List.of("s2", "s1")))));

        var never = unit.summary(ClusterName.BLUE).get(1);
        assertEquals("silent", never.name());
        assertFalse(never.reporting());
        assertEquals(2, never.members());
        assertEquals(List.of("s1", "s2"), never.notReporting());
        assertTrue(never.views().isEmpty());
        assertTrue(never.hasNodesNotRecording());
    }

    private static NodeReport process(ClusterName cluster, String node, UUID incarnation, long sequence, CaptureState state) {
        return new NodeReport(cluster, node, state, 1000L, "kc", new NodeReport.View("v1", List.of("n1", "n2")), List.of(),
                new NodeReport.Facts("1.0.0", "26.6.4", "key", 300L, Map.of(), List.of()), 1).withProcess(incarnation, sequence);
    }

    private static NodeReport process(ClusterName cluster, String node, UUID incarnation, long sequence) {
        return process(cluster, node, incarnation, sequence, CaptureState.RECORDING);
    }

    @Test
    void departureRemovesOnlyTheMatchingIncarnation() {
        var old = UUID.randomUUID();
        var current = UUID.randomUUID();
        unit.put(process(ClusterName.BLUE, "n1", old, 1));
        unit.put(process(ClusterName.BLUE, "n1", current, 1).withSentAt(2));

        unit.depart(process(ClusterName.BLUE, "n1", old, 2).asDeparture());
        assertEquals(current, unit.reports(ClusterName.BLUE).get(0).report().incarnation());

        var departure = process(ClusterName.BLUE, "n1", current, 2).asDeparture();
        unit.depart(departure);
        unit.depart(departure);
        assertTrue(unit.reports(ClusterName.BLUE).isEmpty());
    }

    @Test
    void departureDoesNotRemoveAnotherClusterOrHideAnExpectedMember() {
        var departing = UUID.randomUUID();
        unit.put(process(ClusterName.BLUE, "n1", departing, 1));
        unit.put(process(ClusterName.GREEN, "n1", departing, 1));
        unit.put(viewed("n2", "kc", "v1", List.of("n1", "n2"), CaptureState.RECORDING, List.of()));

        unit.depart(process(ClusterName.BLUE, "n1", departing, 2).asDeparture());

        assertEquals(List.of("n2"), unit.reports(ClusterName.BLUE).stream().map(e -> e.report().nodeName()).toList());
        assertEquals(List.of("n1"), unit.summary(ClusterName.BLUE).get(0).notReporting());
        assertEquals(1, unit.reports(ClusterName.GREEN).size());
    }

    @Test
    void aNewerSequenceAfterAClockResetReplacesTheReportAndKeepsTheNodeLive() {
        var incarnation = UUID.randomUUID();
        unit.put(process(ClusterName.BLUE, "n1", incarnation, 1).withSentAt(100));
        clock.now = clock.now.plusSeconds(3);
        unit.put(process(ClusterName.BLUE, "n1", incarnation, 2).withSentAt(50));

        var entry = unit.reports(ClusterName.BLUE).get(0);
        assertEquals(50, entry.report().sentAt());
        assertEquals(clock.now, entry.receivedAt());
        assertFalse(entry.silent());
    }

    @Test
    void aDuplicateOrLowerSequenceCannotRestoreStaleStateOrRefreshLiveness() {
        var incarnation = UUID.randomUUID();
        unit.put(process(ClusterName.BLUE, "n1", incarnation, 2, CaptureState.RECORDING).withSentAt(50));
        Instant received = clock.now;
        clock.now = clock.now.plusSeconds(3);
        unit.put(process(ClusterName.BLUE, "n1", incarnation, 1, CaptureState.SLEEPING).withSentAt(100));
        unit.put(process(ClusterName.BLUE, "n1", incarnation, 2, CaptureState.SLEEPING).withSentAt(101));

        var entry = unit.reports(ClusterName.BLUE).get(0);
        assertEquals(CaptureState.RECORDING, entry.report().captureState());
        assertEquals(received, entry.receivedAt());
        assertTrue(entry.silent());
    }

    @Test
    void aRestartedProcessUsesTimestampsInsteadOfThePreviousProcessesSequence() {
        var before = UUID.randomUUID();
        var after = UUID.randomUUID();
        unit.put(process(ClusterName.BLUE, "n1", before, 100).withSentAt(50));
        unit.put(process(ClusterName.BLUE, "n1", after, 1, CaptureState.SLEEPING).withSentAt(60));
        unit.put(process(ClusterName.BLUE, "n1", before, 101).withSentAt(55));

        var entry = unit.reports(ClusterName.BLUE).get(0);
        assertEquals(after, entry.report().incarnation());
        assertEquals(CaptureState.SLEEPING, entry.report().captureState());
    }

    @ConfigProperty(name = "quarkus.http.test-port")
    int controllerPort;

    @Inject
    NodeReports reports;

    @Inject
    ObjectMapper mapper;

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpResponse<String> post(String body, String authorization) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + controllerPort + "/q/switchyard/nodes")).POST(HttpRequest.BodyPublishers.ofString(body));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static final String SECRET = "Bearer test-secret-at-least-32-bytes-long";

    private boolean stored(String node) {
        return reports.reports(ClusterName.BLUE).stream().anyMatch(e -> e.report().nodeName().equals(node));
    }

    @Test
    void answers401WithoutTheCorrectSecretAndKeepsNothing() throws Exception {
        String body = mapper.writeValueAsString(report(ClusterName.BLUE, "http-unauth", 1, CaptureState.RECORDING));

        assertEquals(401, post(body, null).statusCode());
        assertEquals(401, post(body, "Bearer wrong-secret-wrong-secret-wrong-secret").statusCode());
        assertFalse(stored("http-unauth"));
    }

    @Test
    void answers400ForInvalidReports() throws Exception {
        assertEquals(400, post("not json", SECRET).statusCode());
        assertEquals(400, post("{}", SECRET).statusCode());
        var blank = mapper.writeValueAsString(report(ClusterName.BLUE, " ", 1, CaptureState.RECORDING));
        assertEquals(400, post(blank, SECRET).statusCode());
        var noInterval = mapper.writeValueAsString(report(ClusterName.BLUE, "http-bad", 1, CaptureState.RECORDING)).replace("\"refreshIntervalMillis\":1000", "\"refreshIntervalMillis\":0");
        assertEquals(400, post(noInterval, SECRET).statusCode());
        assertFalse(stored("http-bad"));
    }

    @Test
    void storesAReportWithTheSecret() throws Exception {
        var response = post(mapper.writeValueAsString(report(ClusterName.BLUE, "http-ok", 1, CaptureState.RECORDING)), SECRET);

        assertEquals(200, response.statusCode());
        assertTrue(stored("http-ok"));
        assertFalse(mapper.readTree(response.body()).path("queueId").asText().isEmpty(), "the reply names the queue the node dispatches to (R-ING-8)");
    }

    @Test
    void departureRequiresAuthenticationAndAProcessIncarnation() throws Exception {
        var node = "http-departure";
        var normal = process(ClusterName.BLUE, node, UUID.randomUUID(), 1);
        assertEquals(200, post(mapper.writeValueAsString(normal), SECRET).statusCode());
        var departure = mapper.writeValueAsString(normal.asDeparture());

        assertEquals(401, post(departure, null).statusCode());
        assertEquals(401, post(departure, "Bearer wrong-secret-wrong-secret-wrong-secret").statusCode());
        assertEquals(400, post(mapper.writeValueAsString(report(ClusterName.BLUE, node, 2, CaptureState.RECORDING).asDeparture()), SECRET).statusCode());
        assertTrue(stored(node));
        assertEquals(204, post(departure, SECRET).statusCode());
        assertEquals(204, post(departure, SECRET).statusCode());
        assertFalse(stored(node));
    }

    private static final UUID PROCESS = UUID.fromString("00000000-0000-0000-0000-000000000001");

    private void obligations(String node, UUID incarnation, String epoch, long committed, long confirmed) {
        unit.put(report(ClusterName.BLUE, node, clock.now.toEpochMilli(), CaptureState.RECORDING)
                .withObligations(new ObligationCounts(incarnation, epoch, committed, confirmed)));
    }

    /** Three reports of one node a second apart, which span the two refresh intervals that a trend needs. */
    private NodeReports.Progress observed(long committed, long confirmed) {
        obligations("n1", PROCESS, "e1", 100, 50);
        clock.now = clock.now.plusSeconds(1);
        obligations("n1", PROCESS, "e1", 100 + committed / 2, 50 + confirmed / 2);
        clock.now = clock.now.plusSeconds(1);
        obligations("n1", PROCESS, "e1", 100 + committed, 50 + confirmed);
        return unit.progress(ClusterName.BLUE);
    }

    // R-STA-45, R-TST-45
    @Test
    void theTrendComparesTheObligationsCommittedAndConfirmedOverTheSameInterval() {
        var shrinking = observed(20, 40);
        assertEquals(NodeReports.Trend.SHRINKING, shrinking.trend());
        assertEquals(10.0, shrinking.committedPerSecond());
        assertEquals(20.0, shrinking.confirmedPerSecond());
        assertEquals(2000L, shrinking.intervalMillis());
        assertEquals(List.of(), shrinking.unknown());

        assertEquals(NodeReports.Trend.GROWING, NodeReports.trend(40, 10));
        assertEquals(NodeReports.Trend.STEADY, NodeReports.trend(20, 19.5));
        assertEquals(NodeReports.Trend.STEADY, NodeReports.trend(0, 0));
    }

    // R-STA-45, R-TST-45
    @Test
    void aGrowingBacklog() {
        assertEquals(NodeReports.Trend.GROWING, observed(40, 10).trend());
    }

    // R-STA-45, R-TST-45
    @Test
    void aSteadyBacklog() {
        assertEquals(NodeReports.Trend.STEADY, observed(40, 39).trend());
    }

    // R-STA-45, R-TST-45
    @Test
    void aSteadyBacklogWithoutWork() {
        var idle = observed(0, 0);
        assertEquals(NodeReports.Trend.STEADY, idle.trend());
        assertFalse(idle.noConfirmations(0), "nothing outstanding is not stuck");
        assertTrue(idle.noConfirmations(3), "outstanding work without confirmations is flagged");
    }

    // R-STA-45, R-TST-45: the nodes count obligations, not attempts, so a retry or a manual removal leaves the confirmed count alone
    @Test
    void outstandingWorkWithoutConfirmationsIsFlagged() {
        var stuck = observed(10, 0);
        assertEquals(NodeReports.Trend.GROWING, stuck.trend());
        assertEquals(0L, stuck.confirmed());
        assertTrue(stuck.noConfirmations(7));
    }

    // R-STA-45, R-TST-45
    @Test
    void tooFewReportsAreUnknownNotZero() {
        assertEquals(List.of(NodeReports.Unobserved.NO_REPORTS), unit.progress(ClusterName.BLUE).unknown());
        obligations("n1", PROCESS, "e1", 0, 0);
        clock.now = clock.now.plusSeconds(1);
        obligations("n1", PROCESS, "e1", 5, 0);
        var few = unit.progress(ClusterName.BLUE);
        assertEquals(NodeReports.Trend.UNKNOWN, few.trend());
        assertEquals(List.of(NodeReports.Unobserved.FEW_SAMPLES), few.unknown());
        assertEquals(null, few.committedPerSecond());
        assertFalse(few.noConfirmations(5), "an unknown trend does not claim that nothing was confirmed");
    }

    // R-STA-45
    @Test
    void aRestartAnotherEpochOrAResetCountIsUnknownUntilItLeavesTheWindow() {
        obligations("n1", PROCESS, "e1", 10, 0);
        clock.now = clock.now.plusSeconds(1);
        UUID restarted = UUID.randomUUID();
        obligations("n1", restarted, "e1", 0, 0);
        clock.now = clock.now.plusSeconds(1);
        obligations("n1", restarted, "e1", 1, 0);
        assertEquals(List.of(NodeReports.Unobserved.RESTARTED), unit.progress(ClusterName.BLUE).unknown());

        var epochs = new NodeReports(clock);
        epochs.put(report(ClusterName.BLUE, "n1", 1, CaptureState.RECORDING).withObligations(new ObligationCounts(PROCESS, "e1", 0, 0)));
        clock.now = clock.now.plusSeconds(1);
        epochs.put(report(ClusterName.BLUE, "n1", 2, CaptureState.RECORDING).withObligations(new ObligationCounts(PROCESS, "e2", 0, 0)));
        clock.now = clock.now.plusSeconds(1);
        epochs.put(report(ClusterName.BLUE, "n1", 3, CaptureState.RECORDING).withObligations(new ObligationCounts(PROCESS, "e2", 1, 1)));
        assertEquals(List.of(NodeReports.Unobserved.RESTARTED), epochs.progress(ClusterName.BLUE).unknown());

        for (int i = 0; i < 61; i++) {
            clock.now = clock.now.plusSeconds(1);
            epochs.put(report(ClusterName.BLUE, "n1", 4 + i, CaptureState.RECORDING).withObligations(new ObligationCounts(PROCESS, "e2", 1 + i, 1 + i)));
        }
        assertEquals(NodeReports.Trend.STEADY, epochs.progress(ClusterName.BLUE).trend());
    }

    // R-STA-45
    @Test
    void aMissedReportOrASilentNodeIsUnknown() {
        obligations("n1", PROCESS, "e1", 0, 0);
        clock.now = clock.now.plusSeconds(1);
        obligations("n1", PROCESS, "e1", 1, 1);
        clock.now = clock.now.plusSeconds(5);
        obligations("n1", PROCESS, "e1", 2, 2);
        clock.now = clock.now.plusSeconds(1);
        obligations("n1", PROCESS, "e1", 3, 3);
        assertEquals(List.of(NodeReports.Unobserved.GAP), unit.progress(ClusterName.BLUE).unknown());

        clock.now = clock.now.plusSeconds(3);
        assertTrue(unit.progress(ClusterName.BLUE).unknown().contains(NodeReports.Unobserved.SILENT_NODES));
    }

    // R-STA-45
    @Test
    void theRatesOfTheNodesAddUp() {
        UUID other = UUID.fromString("00000000-0000-0000-0000-000000000002");
        for (int second = 0; second <= 2; second++) {
            obligations("n1", PROCESS, "e1", 2L * second, second);
            obligations("n2", other, "e1", 4L * second, second);
            clock.now = clock.now.plusSeconds(1);
        }
        clock.now = clock.now.minusSeconds(1);
        var both = unit.progress(ClusterName.BLUE);
        assertEquals(NodeReports.Trend.GROWING, both.trend());
        assertEquals(6.0, both.committedPerSecond());
        assertEquals(2.0, both.confirmedPerSecond());
        assertEquals(12L, both.committed());
    }

    // R-STA-45
    @Test
    void aNodeWithoutCountsMakesTheTrendUnknown() {
        unit.put(report(ClusterName.BLUE, "n1", 1, CaptureState.RECORDING));
        assertEquals(List.of(NodeReports.Unobserved.UNSUPPORTED_NODES), unit.progress(ClusterName.BLUE).unknown());
    }
}
