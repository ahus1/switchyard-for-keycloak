// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CutPage;
import org.keycloak.switchyard.common.CutPage.Blocker;
import org.keycloak.switchyard.common.CutPage.State;
import org.keycloak.switchyard.common.CutTaken;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.routing.ClosingCheck.Verdict;
import org.keycloak.switchyard.proxy.routing.ClosingCheck.Waiting;

/** The closing step's check of the drained-from source, in place of the plan's {@code CutoverTest} for T-431 (R-TST-46). */
class ClosingCheckTest {

    private static final String EPOCH = "epoch-1";
    private static final Duration RETRY = Duration.ofSeconds(1);
    private static final List<StatusCode> NOTHING = List.of();
    private static final List<StatusCode> IN_FLIGHT = List.of(StatusCode.REQUESTS_IN_FLIGHT);
    private static final List<StatusCode> NOT_READY = List.of(StatusCode.NOT_READY);

    /** One source as its cut routes see it: a cut fixes the outstanding obligations at its take and pages the ones still outstanding. */
    private static final class Source {
        final Map<String, Blocker> outstanding = new HashMap<>();
        final Map<String, Set<String>> cuts = new HashMap<>();
        final Set<String> open = new HashSet<>();
        final List<CompletableFuture<CutTaken>> heldTakes = new ArrayList<>();
        final List<String> closes = new ArrayList<>();
        boolean recordsEpoch = true;
        boolean holdTakes;
        int failures;
        int takes;
        int pages;

        void write(String obligation, State state, String attempt) {
            outstanding.put(obligation, new Blocker(obligation, "g-" + obligation, "realm", state, attempt, null, null));
        }

        CutTaken take() {
            takes++;
            if (!recordsEpoch) {
                return new CutTaken(null, null, null, CutTaken.Refusal.EPOCH);
            }
            String cutId = "cut-" + takes;
            cuts.put(cutId, new HashSet<>(outstanding.keySet()));
            open.add(cutId);
            return new CutTaken(cutId, (long) outstanding.size(), null, null);
        }

        CutPage page(String cutId, String after) {
            pages++;
            if (!open.contains(cutId)) {
                return new CutPage(false, List.of(), null);
            }
            List<Blocker> blockers = outstanding.values().stream()
                    .filter(b -> cuts.get(cutId).contains(b.obligationId()))
                    .filter(b -> after == null || b.groupId().compareTo(after) > 0)
                    .sorted((a, b) -> a.groupId().compareTo(b.groupId()))
                    .toList();
            return new CutPage(true, blockers, null);
        }
    }

    private final Map<ClusterName, Source> clusters = new EnumMap<>(Map.of(BLUE, new Source(), GREEN, new Source()));
    private final Map<ClusterName, String> queueIds = new EnumMap<>(Map.of(BLUE, "q-blue-1", GREEN, "q-green-1"));
    private final Map<ClusterName, Integer> negative = new EnumMap<>(Map.of(BLUE, 0, GREEN, 0));
    private final Set<String> admitted = new HashSet<>();
    private final AtomicLong clock = new AtomicLong(1_000);

    private final SwitchEntry.Sources sources = new SwitchEntry.Sources() {
        @Override
        public CompletionStage<CutTaken> take(ClusterName source, String epoch, Long maxBacklog) {
            assertNull(maxBacklog, "the closing cut has no backlog limit");
            Source s = clusters.get(source);
            if (s.failures > 0) {
                s.failures--;
                return CompletableFuture.failedFuture(new IllegalStateException("HTTP 503"));
            }
            if (s.holdTakes) {
                CompletableFuture<CutTaken> held = new CompletableFuture<>();
                s.heldTakes.add(held);
                return held;
            }
            return CompletableFuture.completedFuture(s.take());
        }

        @Override
        public CompletionStage<CutPage> page(ClusterName source, String cutId, String incarnation, String after) {
            Source s = clusters.get(source);
            if (s.failures > 0) {
                s.failures--;
                return CompletableFuture.failedFuture(new IllegalStateException("HTTP 503"));
            }
            return CompletableFuture.completedFuture(s.page(cutId, after));
        }

        @Override
        public CompletionStage<Void> close(ClusterName source, String cutId, boolean complete) {
            Source s = clusters.get(source);
            s.closes.add(cutId + " " + (complete ? "complete" : "invalidate"));
            s.open.remove(cutId);
            return CompletableFuture.completedFuture(null);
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

    private final ClosingCheck check = new ClosingCheck(sources, queues, clock::get, RETRY, Duration.ofSeconds(5));

    /** The source sent the obligation's attempt, and the target's current queue accepted it, which may still wait for its callback. */
    private String admit(ClusterName source, String obligation) {
        String attempt = UUID.randomUUID().toString();
        clusters.get(source).write(obligation, State.IN_FLIGHT, attempt);
        admitted.add(queueIds.get(source.peer()) + " " + attempt + " " + obligation);
        return attempt;
    }

    private Verdict poll(ClusterName source, List<StatusCode> waiting) {
        return check.poll(source, EPOCH, waiting);
    }

    private void pause() {
        clock.addAndGet(RETRY.toNanos());
    }

    @ParameterizedTest
    @EnumSource(ClusterName.class)
    void aChangeCommittedByARequestInFlightHoldsClosingUntilTheQueueAdmitsItButLaterCommitsAndDestinationTrafficDoNot(ClusterName from) {
        Source source = clusters.get(from);
        source.write("late", State.PENDING, null);

        assertEquals(Waiting.REQUESTS, poll(from, IN_FLIGHT).waiting());
        assertEquals(0, source.takes, "the cut waits for the proxies and the requests in flight (R-PRX-159)");

        Verdict blocked = poll(from, NOTHING);
        source.write("after-cut", State.PENDING, null);
        clusters.get(from.peer()).write("destination", State.PENDING, null);
        assertEquals(Waiting.BLOCKED, blocked.waiting());
        assertEquals(from, blocked.source());
        assertEquals("late", blocked.blocker().obligationId());
        assertTrue(blocked.nextAction().contains("cluster " + from), blocked.nextAction());

        admit(from, "late");
        assertEquals(Waiting.BLOCKED, poll(from, NOTHING).waiting(), "a blocked walk runs again only after the pause");
        pause();
        assertTrue(poll(from, NOTHING).clear(), "an obligation committed after the cut does not hold closing");

        check.complete();
        assertEquals(List.of("cut-1 complete"), source.closes);
        assertEquals(0, clusters.get(from.peer()).takes, "the destination's traffic is not checked");
    }

    @ParameterizedTest
    @EnumSource(ClusterName.class)
    void readinessLostDuringClosingMakesTheCheckWalkAgainOnceReadyAndAClearWalkWhileNotReadyDoesNotCount(ClusterName from) {
        admit(from, "o1");
        poll(from, NOTHING);
        assertTrue(poll(from, NOTHING).clear());

        assertEquals(Waiting.CHECKING, poll(from, NOT_READY).waiting(), "readiness lost: the clear walk no longer counts");
        int pages = clusters.get(from).pages;
        assertEquals(Waiting.CHECKING, poll(from, NOT_READY).waiting());
        assertEquals(pages, clusters.get(from).pages, "no walk while something else holds the step");

        Verdict ready = poll(from, NOTHING);
        assertTrue(ready.clear(), "ready again: the walk is repeated before completion");
        assertEquals(pages + 1, clusters.get(from).pages);

        Source fresh = clusters.get(from.peer());
        admit(from.peer(), "o2");
        assertEquals(Waiting.CHECKING, check.poll(from.peer(), EPOCH, NOT_READY).waiting(), "the other direction starts its own cut");
        assertEquals(List.of("cut-1 invalidate"), clusters.get(from).closes);
        assertEquals(Waiting.CHECKING, check.poll(from.peer(), EPOCH, NOT_READY).waiting(), "a walk begun while not ready does not count");
        assertTrue(check.poll(from.peer(), EPOCH, NOTHING).clear());
        assertEquals(2, fresh.pages);
    }

    @Test
    void aReplacedQueueNeedsTheMembersAdmittedAgainByTheNewIncarnation() {
        admit(BLUE, "o1");
        poll(BLUE, NOTHING);
        assertTrue(poll(BLUE, NOTHING).clear());

        queueIds.put(GREEN, "q-green-2");
        Verdict lost = poll(BLUE, NOTHING);
        assertEquals(Waiting.BLOCKED, lost.waiting(), "the lost queue's admission does not count for the new one");
        assertEquals("o1", lost.blocker().obligationId());

        admit(BLUE, "o1");
        pause();
        assertTrue(poll(BLUE, NOTHING).clear());
        assertEquals(1, clusters.get(BLUE).takes, "a replaced queue keeps the cut");
    }

    @Test
    void aFailedSpillWriteHoldsClosingUntilTheSourceAcknowledgesItThenTheCutIsWalkedAgain() {
        admit(BLUE, "o1");
        poll(BLUE, NOTHING);
        assertTrue(poll(BLUE, NOTHING).clear());

        negative.put(BLUE, 1);
        Verdict failed = poll(BLUE, NOTHING);
        assertEquals(Waiting.NEGATIVE_PENDING, failed.waiting());
        assertEquals(1L, failed.count());
        assertTrue(failed.nextAction().contains("1 failed deliveries"), failed.nextAction());

        negative.put(BLUE, 0);
        clusters.get(BLUE).write("o1", State.PENDING, null);
        Verdict after = poll(BLUE, NOTHING);
        assertEquals(Waiting.BLOCKED, after.waiting(), "the walk after the acknowledgement finds the obligation the source must send again");
        admit(BLUE, "o1");
        pause();
        assertTrue(poll(BLUE, NOTHING).clear());
    }

    @Test
    void aLostReplyDoesNotHideASecondUnsentMemberAndAnInFlightAttemptWaitingForItsCallbackDoesNotHold() {
        admit(BLUE, "a-delayed-callback");
        clusters.get(BLUE).write("b-unsent", State.RESERVED, UUID.randomUUID().toString());
        poll(BLUE, NOTHING);

        Verdict blocked = poll(BLUE, NOTHING);
        assertEquals(Waiting.BLOCKED, blocked.waiting());
        assertEquals("b-unsent", blocked.blocker().obligationId());

        admit(BLUE, "b-unsent");
        pause();
        assertTrue(poll(BLUE, NOTHING).clear());
    }

    @Test
    void cancellingInvalidatesTheCutAlsoWhenItsTakeAnswersAfterwards() {
        Source blue = clusters.get(BLUE);
        blue.holdTakes = true;
        assertEquals(Waiting.CHECKING, poll(BLUE, NOTHING).waiting());
        check.cancel();
        blue.heldTakes.getFirst().complete(blue.take());
        assertEquals(List.of("cut-1 invalidate"), blue.closes);

        blue.holdTakes = false;
        poll(BLUE, NOTHING);
        assertTrue(poll(BLUE, NOTHING).clear());
        check.cancel();
        assertEquals(List.of("cut-1 invalidate", "cut-2 invalidate"), blue.closes);
    }

    @Test
    void anUnansweredOrUnrecordingSourceKeepsClosingAndIsAskedAgainAfterThePause() {
        Source blue = clusters.get(BLUE);
        blue.failures = 1;
        poll(BLUE, NOTHING);
        Verdict unavailable = poll(BLUE, NOTHING);
        assertEquals(Waiting.UNAVAILABLE, unavailable.waiting());
        assertTrue(unavailable.nextAction().contains("HTTP 503"), unavailable.nextAction());
        pause();
        assertTrue(poll(BLUE, NOTHING).clear());

        check.cancel();
        blue.recordsEpoch = false;
        poll(BLUE, NOTHING);
        assertEquals(Waiting.EPOCH, poll(BLUE, NOTHING).waiting());
    }

    @Test
    void anInvalidatedCutIsTakenAgain() {
        admit(BLUE, "o1");
        poll(BLUE, NOTHING);
        assertTrue(poll(BLUE, NOTHING).clear());

        clusters.get(BLUE).open.clear();
        poll(BLUE, NOT_READY);
        assertEquals(Waiting.CHECKING, poll(BLUE, NOTHING).waiting(), "the walk finds the cut invalidated");
        assertTrue(poll(BLUE, NOTHING).clear());
        assertEquals(2, clusters.get(BLUE).takes);
    }
}
