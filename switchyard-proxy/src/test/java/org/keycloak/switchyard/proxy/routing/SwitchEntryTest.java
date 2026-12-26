// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.common.ClusterName.BLUE;
import static org.keycloak.switchyard.common.ClusterName.GREEN;

import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CutPage;
import org.keycloak.switchyard.common.CutPage.Blocker;
import org.keycloak.switchyard.common.CutPage.State;
import org.keycloak.switchyard.common.CutTaken;
import org.keycloak.switchyard.proxy.routing.SwitchEntry.Entry;
import org.keycloak.switchyard.proxy.routing.SwitchEntry.Refusal;

class SwitchEntryTest {

    private static final String EPOCH = "epoch-1";
    private static final long LIMIT = 100;
    private static final Duration BUDGET = Duration.ofSeconds(10);
    private static final Duration RETRY = Duration.ofMillis(100);

    /** One source as its cut routes see it: a cut fixes the outstanding obligations at its take and pages the ones still outstanding. */
    private static final class Source {
        final Map<String, Blocker> outstanding = new HashMap<>();
        final Map<String, Set<String>> cuts = new HashMap<>();
        final Set<String> open = new HashSet<>();
        boolean recordsEpoch = true;
        int failures;
        int pageSize = 1_000;
        int takes;

        void write(String obligation, State state, String attempt) {
            outstanding.put(obligation, new Blocker(obligation, "g-" + obligation, "realm", state, attempt, null, null));
        }

        CutTaken take(Long maxBacklog) {
            takes++;
            if (!recordsEpoch) {
                return new CutTaken(null, null, null, CutTaken.Refusal.EPOCH);
            }
            if (maxBacklog != null && outstanding.size() > maxBacklog) {
                return new CutTaken(null, (long) outstanding.size(), null, CutTaken.Refusal.BACKLOG);
            }
            String cutId = "cut-" + UUID.randomUUID();
            cuts.put(cutId, new HashSet<>(outstanding.keySet()));
            open.add(cutId);
            return new CutTaken(cutId, (long) outstanding.size(), null, null);
        }

        CutPage page(String cutId, String incarnation, String after) {
            if (!open.contains(cutId)) {
                return new CutPage(false, List.of(), null);
            }
            List<Blocker> blockers = outstanding.values().stream()
                    .filter(b -> cuts.get(cutId).contains(b.obligationId()))
                    .filter(b -> !(b.state() == State.QUEUED && incarnation != null && incarnation.equals(b.incarnation())))
                    .filter(b -> after == null || b.groupId().compareTo(after) > 0)
                    .sorted((a, b) -> a.groupId().compareTo(b.groupId()))
                    .toList();
            if (blockers.size() > pageSize) {
                List<Blocker> page = blockers.subList(0, pageSize);
                return new CutPage(true, page, page.getLast().groupId());
            }
            return new CutPage(true, blockers, null);
        }
    }

    private final Map<ClusterName, Source> clusters = new EnumMap<>(Map.of(BLUE, new Source(), GREEN, new Source()));
    private final Map<ClusterName, String> queueIds = new EnumMap<>(Map.of(BLUE, "q-blue-1", GREEN, "q-green-1"));
    private final Map<ClusterName, Integer> negative = new EnumMap<>(Map.of(BLUE, 0, GREEN, 0));
    private final Set<String> admitted = new HashSet<>();
    private final List<String> closes = new CopyOnWriteArrayList<>();
    private final AtomicLong clock = new AtomicLong(1_000);
    private final List<Runnable> betweenWalks = new ArrayList<>();
    private int pauses;

    private final SwitchEntry.Sources sources = new SwitchEntry.Sources() {
        @Override
        public CompletionStage<CutTaken> take(ClusterName source, String epoch, Long maxBacklog) {
            Source s = clusters.get(source);
            if (s.failures > 0) {
                s.failures--;
                return CompletableFuture.failedFuture(new IllegalStateException("HTTP 503"));
            }
            return CompletableFuture.completedFuture(s.take(maxBacklog));
        }

        @Override
        public CompletionStage<CutPage> page(ClusterName source, String cutId, String incarnation, String after) {
            Source s = clusters.get(source);
            if (s.failures > 0) {
                s.failures--;
                return CompletableFuture.failedFuture(new IllegalStateException("HTTP 503"));
            }
            return CompletableFuture.completedFuture(s.page(cutId, incarnation, after));
        }

        @Override
        public CompletionStage<Void> close(ClusterName source, String cutId, boolean complete) {
            closes.add(source + " " + (complete ? "complete" : "invalidate"));
            return clusters.get(source).open.remove(cutId) ? CompletableFuture.completedFuture(null)
                    : CompletableFuture.failedFuture(new IllegalStateException("HTTP 409"));
        }
    };

    private final SwitchEntry.Queues queues = new SwitchEntry.Queues() {
        @Override
        public String queueId(ClusterName target) {
            return queueIds.get(target);
        }

        @Override
        public int negativePending(ClusterName source) {
            return negative.get(source);
        }

        @Override
        public boolean admitted(ClusterName source, String realmId, String epoch, UUID attemptId, String obligationId) {
            return EPOCH.equals(epoch) && admitted.contains(queueIds.get(source.peer()) + " " + attemptId + " " + obligationId);
        }
    };

    private final SwitchEntry entry = new SwitchEntry(sources, queues, delay -> {
        pauses++;
        clock.addAndGet(delay.toNanos());
        if (!betweenWalks.isEmpty()) {
            betweenWalks.removeFirst().run();
        }
        return CompletableFuture.completedFuture(null);
    }, clock::get, LIMIT, BUDGET, RETRY);

    /** A cutover from BLUE to GREEN: GREEN is not serving. */
    private Entry enter(Map<ClusterName, Long> reported, boolean force) {
        return entry.enter(EPOCH, reported, GREEN, force).toCompletableFuture().join();
    }

    private Entry enter() {
        return enter(Map.of(), false);
    }

    /** The source's obligation is in flight under an attempt that the current queue of its peer admitted. */
    private void admit(ClusterName source, String obligation) {
        String attempt = UUID.randomUUID().toString();
        clusters.get(source).write(obligation, State.IN_FLIGHT, attempt);
        admitted.add(queueIds.get(source.peer()) + " " + attempt + " " + obligation);
    }

    private long elapsed() {
        return clock.get() - 1_000;
    }

    @Test
    void entersAtOnceWhenOnlyAdmittedAttemptsWhoseCallbacksAreDelayedAreLeftAndCompletesTheCutsOnCommit() {
        admit(BLUE, "o1");
        clusters.get(BLUE).outstanding.put("o2", new Blocker("o2", "g-o2", "realm", State.QUEUED, null, "q-green-1", null));

        Entry entered = enter();

        assertTrue(entered.entered(), "R-PRX-156: accepted by the current queue, no wait for the positive callbacks");
        assertEquals(0, pauses);
        assertEquals(Set.of(BLUE, GREEN), entered.cuts().keySet());
        assertEquals("q-green-1", entered.cuts().get(BLUE).incarnation(), "the serving source's cut is checked against its peer's queue");
        assertNull(entered.cuts().get(GREEN).incarnation(), "the cut of the cluster that is not serving is never pinned to a queue");
        assertEquals(entered, entry.recheck(entered).toCompletableFuture().join());
        entry.close(entered, true).toCompletableFuture().join();
        assertEquals(Set.of("BLUE complete", "GREEN complete"), Set.copyOf(closes));
    }

    @Test
    void waitsForAPreEntryGroupThatTheQueueAdmitsLateWhileNewWritesAfterTheTakeDoNotHoldTheEntry() {
        clusters.get(BLUE).write("o1", State.PENDING, null);
        betweenWalks.add(() -> {
            clusters.get(BLUE).write("late-1", State.PENDING, null);
            admit(BLUE, "o1");
        });
        betweenWalks.add(() -> clusters.get(BLUE).write("late-2", State.DEAD_LETTER, null));

        Entry entered = enter();

        assertTrue(entered.entered(), "R-DLV-12: the late admission joins the entry, and the later writes are not part of its cut");
        assertEquals(1, pauses);
        assertEquals(1, clusters.get(BLUE).takes);
    }

    @Test
    void refusesWith409WhenABlockerOutlastsTheDeadlineAndInvalidatesBothCuts() {
        clusters.get(GREEN).write("o1", State.DEAD_LETTER, null);

        Entry refused = enter();

        assertEquals(Refusal.BLOCKED, refused.refusal());
        assertEquals(GREEN, refused.source());
        assertEquals("o1", refused.blocker().obligationId());
        assertEquals(BUDGET.toNanos(), elapsed(), "R-PRX-156: one deadline, never longer");
        assertEquals(Set.of("BLUE invalidate", "GREEN invalidate"), Set.copyOf(closes));
        assertTrue(clusters.get(BLUE).open.isEmpty() && clusters.get(GREEN).open.isEmpty());
    }

    @Test
    void takesAnInvalidatedCutAgainWithoutRestartingTheDeadline() {
        clusters.get(BLUE).write("o1", State.RESERVED, null);
        betweenWalks.add(() -> clusters.get(BLUE).open.clear());
        betweenWalks.add(() -> admit(BLUE, "o1"));

        Entry entered = enter();

        assertTrue(entered.entered());
        assertEquals(2, clusters.get(BLUE).takes, "the source invalidated the first cut");
        assertEquals(2, pauses);

        clusters.get(BLUE).write("o2", State.PENDING, null);
        clock.set(1_000);
        pauses = 0;
        betweenWalks.add(() -> clusters.get(BLUE).open.clear());
        Entry refused = enter();
        assertEquals(Refusal.BLOCKED, refused.refusal());
        assertEquals(BUDGET.toNanos(), elapsed(), "a retake keeps the first deadline");
    }

    @Test
    void aReplacedQueueTurnsWhatItAdmittedIntoBlockersAndRefusesAnEntryCheckedAgainstIt() {
        admit(BLUE, "o1");
        Entry entered = enter();
        assertTrue(entered.entered());

        queueIds.put(GREEN, "q-green-2");
        Entry refused = entry.recheck(entered).toCompletableFuture().join();

        assertEquals(Refusal.REPLACED, refused.refusal());
        assertEquals(BLUE, refused.source());
        assertEquals(Set.of("BLUE invalidate", "GREEN invalidate"), Set.copyOf(closes));

        closes.clear();
        pauses = 0;
        clock.set(1_000);
        betweenWalks.add(() -> admit(BLUE, "o1"));
        Entry again = enter();
        assertTrue(again.entered(), "the attempt that the new queue admitted joins");
        assertEquals(1, pauses, "the admission by the replaced queue no longer counts");
        assertEquals("q-green-2", again.cuts().get(BLUE).incarnation());
    }

    @Test
    void refusesOnUnacknowledgedNegativeOutcomesBeforeTheTakeDuringTheWaitAndAtTheRecheckEvenWhenForced() {
        negative.put(GREEN, 2);
        for (boolean force : List.of(false, true)) {
            Entry refused = enter(Map.of(), force);
            assertEquals(Refusal.NEGATIVE_PENDING, refused.refusal(), "R-DLV-32, R-PRX-154");
            assertEquals(GREEN, refused.source());
            assertEquals(2L, refused.count());
        }
        assertEquals(0, clusters.get(BLUE).takes + clusters.get(GREEN).takes);

        negative.put(GREEN, 0);
        clusters.get(BLUE).write("o1", State.PENDING, null);
        betweenWalks.add(() -> {
            negative.put(BLUE, 1);
            admit(BLUE, "o1");
        });
        Entry refused = enter();
        assertEquals(Refusal.NEGATIVE_PENDING, refused.refusal());
        assertEquals(Set.of("BLUE invalidate", "GREEN invalidate"), Set.copyOf(closes));

        negative.put(BLUE, 0);
        Entry entered = enter();
        assertTrue(entered.entered());
        negative.put(GREEN, 1);
        assertEquals(Refusal.NEGATIVE_PENDING, entry.recheck(entered).toCompletableFuture().join().refusal());
    }

    @Test
    void refusesABacklogAboveTheLimitFromTheReportsOrTheTakeAndForceSkipsTheLimit() {
        Entry reported = enter(Map.of(GREEN, LIMIT + 1), false);
        assertEquals(Refusal.BACKLOG_TOO_LARGE, reported.refusal(), "R-PRX-162: refused on the reports before any take");
        assertEquals(GREEN, reported.source());
        assertEquals(LIMIT + 1, reported.count());
        assertEquals(LIMIT, reported.limit());
        assertEquals(0, clusters.get(BLUE).takes + clusters.get(GREEN).takes);

        for (int i = 0; i <= LIMIT; i++) {
            clusters.get(BLUE).write("o" + i, State.PENDING, null);
        }
        Entry counted = enter(Map.of(BLUE, 1L), false);
        assertEquals(Refusal.BACKLOG_TOO_LARGE, counted.refusal(), "the source's exact count, not the stale report");
        assertEquals(BLUE, counted.source());
        assertEquals(LIMIT + 1, counted.count());
        assertTrue(clusters.get(GREEN).open.isEmpty(), "the other source's cut is invalidated");

        Entry forced = enter(Map.of(BLUE, LIMIT + 1), true);
        assertTrue(forced.entered(), "force skips the limit and the wait");
        assertEquals(0, pauses);
        assertEquals(LIMIT + 1, forced.forced().get(BLUE).blockers().size());
        assertEquals(0, forced.forced().get(BLUE).omitted());
        assertTrue(forced.forced().get(GREEN).blockers().isEmpty());
    }

    @Test
    void forceListsTheBlockersOfEveryPageButNeitherAnUnrecordedEpochNorAnUnavailableSourcePasses() {
        Source blue = clusters.get(BLUE);
        blue.pageSize = 2;
        blue.write("o1", State.PENDING, null);
        blue.write("o2", State.DEAD_LETTER, null);
        blue.write("o3", State.QUEUED, null);
        admit(BLUE, "o4");
        blue.write("o5", State.IN_FLIGHT, UUID.randomUUID().toString());

        Entry forced = enter(Map.of(), true);

        assertTrue(forced.entered());
        assertEquals(List.of("o1", "o2", "o3", "o5"), forced.forced().get(BLUE).blockers().stream().map(Blocker::obligationId).toList(),
                "all pages, without the admitted attempt");
        assertNull(forced.refusal());
        entry.close(forced, false).toCompletableFuture().join();

        clusters.get(GREEN).recordsEpoch = false;
        Entry epoch = enter(Map.of(), true);
        assertEquals(Refusal.EPOCH, epoch.refusal(), "R-PRX-154: force never skips the epoch");
        assertEquals(GREEN, epoch.source());
        assertTrue(blue.open.isEmpty(), "BLUE's cut is invalidated");

        clusters.get(GREEN).recordsEpoch = true;
        clusters.get(GREEN).failures = Integer.MAX_VALUE;
        clock.set(1_000);
        Entry unavailable = enter(Map.of(), true);
        assertEquals(Refusal.UNAVAILABLE, unavailable.refusal(), "force never skips a source's answer");
        assertEquals(BUDGET.toNanos(), elapsed());
        assertFalse(unavailable.reason().isEmpty());
    }

    @Test
    void theClusterThatIsNotServingBlocksUntilItsObligationsAreAppliedEvenWhenTheQueueAcceptedThem() {
        clusters.get(GREEN).outstanding.put("o1", new Blocker("o1", "g-o1", "realm", State.QUEUED, null, "q-blue-1", null));
        admit(GREEN, "o2");
        betweenWalks.add(() -> clusters.get(GREEN).outstanding.remove("o1"));
        betweenWalks.add(() -> clusters.get(GREEN).outstanding.remove("o2"));

        Entry entered = enter();

        assertTrue(entered.entered(), "R-PRX-156: an accepted or admitted update of the cluster that is not serving counts only once applied");
        assertEquals(2, pauses);
    }

    @Test
    void aParkedGroupOfTheClusterThatIsNotServingIsNeitherAppliedNorSupersededAndListedWhenForced() {
        clusters.get(GREEN).write("o1", State.PARKED, null);

        Entry refused = enter();
        assertEquals(Refusal.BLOCKED, refused.refusal());
        assertEquals(GREEN, refused.source());

        clock.set(1_000);
        Entry forced = enter(Map.of(), true);
        assertTrue(forced.entered());
        assertEquals(List.of("o1"), forced.forced().get(GREEN).blockers().stream().map(Blocker::obligationId).toList());
    }

    @Test
    void aReplacedQueueDoesNotRefuseTheCutOfTheClusterThatIsNotServing() {
        Entry entered = enter();
        assertTrue(entered.entered());

        queueIds.put(BLUE, "q-blue-2");

        assertEquals(entered, entry.recheck(entered).toCompletableFuture().join());
    }

    @Test
    void aSourceThatFailsBrieflyIsAskedAgainWithinTheDeadline() {
        clusters.get(BLUE).failures = 2;
        admit(BLUE, "o1");

        Entry entered = enter();

        assertTrue(entered.entered());
        assertEquals(2, pauses);
    }
}
