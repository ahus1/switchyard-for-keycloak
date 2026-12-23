// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.proxy.state.CaptureBarrier.Kind.CANCELLED;
import static org.keycloak.switchyard.proxy.state.CaptureBarrier.Kind.IDLE;
import static org.keycloak.switchyard.proxy.state.CaptureBarrier.Kind.PENDING;
import static org.keycloak.switchyard.proxy.state.CaptureBarrier.Kind.RECORDING;
import static org.keycloak.switchyard.proxy.state.CaptureBarrier.Kind.RELEASED;
import static org.keycloak.switchyard.proxy.state.CaptureBarrier.Kind.STOPPING;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.Mode;

// R-CAP-23, R-CAP-24, R-STA-35, R-STA-36, R-CAP-7, R-CAP-10, D-315
class CaptureBarrierTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-02T03:04:05Z"), ZoneOffset.UTC);

    @TempDir
    Path dir;

    private final AtomicLong rulesRevision = new AtomicLong();
    private final List<CaptureState> pushed = new ArrayList<>();
    private final List<CompletableFuture<Map<ClusterName, CaptureState>>> pushes = new ArrayList<>();
    // when set, a push stays in flight until the test completes it; otherwise every cluster answers with the state the push read
    private boolean manual;
    private Runnable duringPush = () -> {
    };

    private record Controller(StateStore store, ProxyMembership membership, CaptureBarrier barrier) {
    }

    private Controller controller(StateStore store) {
        ProxyMembership membership = new ProxyMembership(store);
        return new Controller(store, membership, new CaptureBarrier(store, membership, rulesRevision::get, () -> "hash", () -> {
            assertTrue(Thread.holdsLock(membership), "the push starts under the registration and barrier boundary");
            CaptureState seen = store.current().capture();
            pushed.add(seen);
            duringPush.run();
            var answer = new CompletableFuture<Map<ClusterName, CaptureState>>();
            pushes.add(answer);
            if (!manual) {
                answer.complete(all(seen));
            }
            return answer;
        }, state -> true, CLOCK));
    }

    private static Map<ClusterName, CaptureState> all(CaptureState state) {
        Map<ClusterName, CaptureState> answers = new EnumMap<>(ClusterName.class);
        for (ClusterName cluster : ClusterName.values()) {
            answers.put(cluster, state);
        }
        return answers;
    }

    private Controller memory() {
        return controller(new InMemoryStateStore(Mode.BLUE, CLOCK));
    }

    private long join(Controller c, String pod) {
        var counter = c.membership().issueCounter(pod, pod + "-i", 0);
        assertEquals(ProxyMembership.Outcome.OK, c.membership().register(pod, pod + "-i", counter.value()).outcome());
        return c.membership().openSession(pod, pod + "-i").value();
    }

    private void apply(Controller c, String pod, long session, long sample, long version) {
        assertTrue(c.membership().report(pod, pod + "-i", session, sample, version).ok());
    }

    private static long version(Controller c) {
        return c.store().current().controller().desiredVersion();
    }

    private static boolean frozen(Controller c) {
        return CaptureBarrier.frozen(c.store().current());
    }

    private static CaptureState capture(Controller c) {
        return c.store().current().capture();
    }

    private static Controller sleeping(Controller c) {
        c.store().setCapture(CaptureState.SLEEPING, "test");
        return c;
    }

    @Test
    void withoutKnownProxiesTheStartRecordsAtOnceAsBefore() {
        Controller c = sleeping(memory());
        var result = c.barrier().requestStart("op");
        assertEquals(RECORDING, result.kind());
        assertEquals(CaptureState.RECORDING, capture(c));
        assertNull(c.store().current().controller().pendingCapture());
        assertEquals(List.of(CaptureState.RECORDING), pushed);
        assertEquals(RECORDING, c.barrier().requestStart("op").kind(), "a repeated start is idempotent");
        assertEquals(1, pushed.size());
    }

    @Test
    void theStartIsPendingAndFrozenUntilEveryProxyAppliedTheFreeze() {
        Controller c = sleeping(memory());
        long a = join(c, "a");
        long b = join(c, "b");
        long before = version(c);

        var pending = c.barrier().requestStart("op");

        assertEquals(PENDING, pending.kind());
        assertEquals(List.of("a", "b"), pending.blockers());
        assertTrue(pending.version() > before, "the freeze is a new desired-state version");
        assertEquals(pending.version(), version(c));
        assertEquals(CaptureState.SLEEPING, capture(c), "no recording before the barrier completes");
        assertEquals(List.of(), pushed, "no push before the barrier completes");
        assertTrue(frozen(c), "the pending start publishes the frozen state");
        assertEquals(CaptureState.RECORDING, c.store().current().controller().pendingCapture().target());

        apply(c, "a", a, 1, before);
        assertEquals(List.of("a", "b"), c.barrier().evaluate().blockers(), "the previous version is not the freeze");
        apply(c, "a", a, 2, pending.version());
        var one = c.barrier().evaluate();
        assertEquals(PENDING, one.kind());
        assertEquals(List.of("b"), one.blockers());

        apply(c, "b", b, 1, pending.version());
        assertEquals(RECORDING, c.barrier().evaluate().kind());
        assertEquals(CaptureState.RECORDING, capture(c));
        assertNull(c.store().current().controller().pendingCapture());
    }

    @Test
    void aProxyJoiningDuringTheBarrierIsWaitedFor() {
        Controller c = sleeping(memory());
        long a = join(c, "a");
        var pending = c.barrier().requestStart("op");
        apply(c, "a", a, 1, pending.version());

        long b = join(c, "b");

        var waiting = c.barrier().evaluate();
        assertEquals(PENDING, waiting.kind());
        assertEquals(List.of("b"), waiting.blockers(), "the late joiner has not applied the freeze");
        assertEquals(CaptureState.SLEEPING, capture(c));

        apply(c, "b", b, 1, pending.version());
        assertEquals(RECORDING, c.barrier().evaluate().kind());
    }

    @Test
    void aJoinIsSerializedWithTheTransitionToRecording() throws InterruptedException {
        Controller c = sleeping(memory());
        long a = join(c, "a");
        var pending = c.barrier().requestStart("op");
        apply(c, "a", a, 1, pending.version());

        // registration needs the same boundary, so it cannot complete inside the barrier's decision
        Thread joiner = new Thread(() -> join(c, "b"));
        var result = c.membership().serialized(() -> {
            joiner.start();
            return c.barrier().evaluate();
        });
        assertEquals(RECORDING, result.kind());
        joiner.join();
        assertEquals(CaptureState.RECORDING, capture(c));
        assertEquals(List.of("b"), c.membership().unacknowledged(pending.version()), "the joiner registered after recording began and first receives the frozen state");
        assertTrue(frozen(c));
    }

    @Test
    void anUnavailableProxyBlocksUntilItDepartedOrIsFenced() {
        Controller c = sleeping(memory());
        long a = join(c, "a");
        join(c, "silent");
        join(c, "gone");
        var pending = c.barrier().requestStart("op");
        apply(c, "a", a, 1, pending.version());

        assertEquals(List.of("silent", "gone"), c.barrier().evaluate().blockers());
        long counter = c.store().current().controller().members().get("gone").registrationCounter();
        assertTrue(c.membership().depart("gone", "gone-i", counter).ok());
        assertEquals(List.of("silent"), c.barrier().evaluate().blockers());
        assertEquals(PENDING, c.barrier().evaluate().kind(), "a timeout is not fencing");

        long silent = c.store().current().controller().members().get("silent").registrationCounter();
        assertTrue(c.membership().fence("silent", "silent-i", silent, "op", true).ok());
        assertEquals(RECORDING, c.barrier().evaluate().kind());
    }

    @Test
    void aCancelBeforeRecordingBeganPublishesTheUnfrozenStateAndNeverPushes() {
        Controller c = sleeping(memory());
        long a = join(c, "a");
        var pending = c.barrier().requestStart("op");
        apply(c, "a", a, 1, pending.version());

        var cancelled = c.barrier().cancel();

        assertEquals(CANCELLED, cancelled.kind());
        assertTrue(cancelled.version() > pending.version());
        assertFalse(frozen(c));
        assertNull(c.store().current().controller().pendingCapture());
        assertEquals(CaptureState.SLEEPING, capture(c));
        assertEquals(IDLE, c.barrier().evaluate().kind(), "the late acknowledgements cannot start recording");
        assertEquals(List.of(), pushed, "no recording push after the cancellation");
        assertEquals(List.of("a"), c.barrier().releaseWarnings(), "the proxy has not applied the unfrozen state");
        apply(c, "a", a, 2, cancelled.version());
        assertEquals(List.of(), c.barrier().releaseWarnings());
    }

    @Test
    void aCancelAfterRecordingBeganCancelsNothing() {
        Controller c = sleeping(memory());
        assertEquals(RECORDING, c.barrier().requestStart("op").kind());

        var late = c.barrier().cancel();

        assertEquals(RECORDING, late.kind(), "the response must not claim a cancellation after recording was sent");
        assertEquals(CaptureState.RECORDING, capture(c));
        assertTrue(frozen(c));
    }

    @Test
    void aStopCancelsAPendingStartAndAnotherStartAfterwardsIsPendingAgain() {
        Controller c = sleeping(memory());
        long a = join(c, "a");
        c.barrier().requestStart("op");

        assertEquals(CANCELLED, c.barrier().requestStop("op").kind());
        assertFalse(frozen(c));

        var again = c.barrier().requestStart("op");
        assertEquals(PENDING, again.kind());
        apply(c, "a", a, 1, again.version());
        assertEquals(RECORDING, c.barrier().evaluate().kind());
    }

    @Test
    void theFirstPushStartsUnderTheBoundaryAndALateCancelCannotInterleave() throws Exception {
        manual = true;
        Controller c = sleeping(memory());
        long a = join(c, "a");
        var pending = c.barrier().requestStart("op");
        apply(c, "a", a, 1, pending.version());
        List<CaptureBarrier.Result> raced = new ArrayList<>();
        List<Thread> threads = new ArrayList<>();
        duringPush = () -> {
            Thread cancel = new Thread(() -> raced.add(c.barrier().cancel()));
            Thread join = new Thread(() -> join(c, "b"));
            threads.add(cancel);
            threads.add(join);
            cancel.start();
            join.start();
        };

        var result = c.barrier().evaluate();

        assertEquals(RECORDING, result.kind());
        assertNotNull(result.push());
        assertFalse(result.push().toCompletableFuture().isDone(), "the push is in flight and no lock waits for it");
        assertEquals(List.of(CaptureState.RECORDING), pushed, "the push read the recording state before any cancellation could run");
        for (Thread t : threads) {
            t.join();
        }
        assertEquals(RECORDING, raced.get(0).kind(), "the cancellation ran after the push started and cancels nothing");
        assertEquals(CaptureState.RECORDING, capture(c));
        assertEquals(List.of("b"), c.membership().unacknowledged(pending.version()));
    }

    @Test
    void aCancelThatWinsTheBoundaryBeforeTheLastAcknowledgementStartsNoPush() {
        Controller c = sleeping(memory());
        long a = join(c, "a");
        var pending = c.barrier().requestStart("op");

        assertEquals(CANCELLED, c.barrier().cancel().kind());
        apply(c, "a", a, 1, pending.version());
        assertEquals(IDLE, c.barrier().evaluate().kind());

        assertEquals(List.of(), pushed);
    }

    @Test
    void aRestartedControllerKeepsThePendingStartAndWaitsForNewReports() {
        var first = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        Controller c = sleeping(controller(first));
        long a = join(c, "a");
        long b = join(c, "b");
        var pending = c.barrier().requestStart("op");
        apply(c, "a", a, 1, pending.version());
        apply(c, "b", b, 1, pending.version());

        // the acknowledgements were only in memory: the restarted controller has the pending start and the members, not the reports
        Controller restarted = controller(FileStateStore.open(dir, Mode.BLUE, CLOCK));
        assertTrue(frozen(restarted));
        assertEquals(CaptureState.SLEEPING, capture(restarted));
        var resumed = restarted.barrier().evaluate();
        assertEquals(PENDING, resumed.kind());
        assertEquals(List.of("a", "b"), resumed.blockers());
        assertEquals(pending.version(), resumed.version());

        long a2 = restarted.membership().openSession("a", "a-i").value();
        apply(restarted, "a", a2, 1, pending.version());
        assertEquals(List.of("b"), restarted.barrier().evaluate().blockers());
        long b2 = restarted.membership().openSession("b", "b-i").value();
        apply(restarted, "b", b2, 1, pending.version());
        assertEquals(RECORDING, restarted.barrier().evaluate().kind());
        assertEquals(CaptureState.RECORDING, FileStateStore.open(dir, Mode.BLUE, CLOCK).current().capture());
    }

    @Test
    void aBegunStartLeftBehindByACrashIsFinishedNotCancelled() {
        Controller c = sleeping(memory());
        long a = join(c, "a");
        var pending = c.barrier().requestStart("op");
        apply(c, "a", a, 1, pending.version());
        // the crash came after the capture state was persisted and before the pending start was cleared
        c.store().setCapture(CaptureState.RECORDING, "capture", "op");

        var cancel = c.barrier().cancel();

        assertEquals(RECORDING, cancel.kind(), "recording may already be sent, so no cancellation is reported");
        assertEquals(CaptureState.RECORDING, capture(c));
        assertNull(c.store().current().controller().pendingCapture());
        assertTrue(frozen(c));
        assertEquals(List.of(CaptureState.RECORDING), pushed, "the push of the begun start is started");
    }

    @Test
    void aStopOfABegunStartKeepsTheFreezeUntilTheClustersStopped() {
        manual = true;
        Controller c = sleeping(memory());
        long a = join(c, "a");
        var pending = c.barrier().requestStart("op");
        apply(c, "a", a, 1, pending.version());
        c.store().setCapture(CaptureState.RECORDING, "capture", "op");

        var stop = c.barrier().requestStop("op");

        assertEquals(STOPPING, stop.kind(), "the begun start is not released as a cancellation");
        assertEquals(CaptureState.SLEEPING, capture(c));
        assertTrue(frozen(c));
        assertEquals(CaptureState.SLEEPING, c.store().current().controller().pendingCapture().target());
    }

    @Test
    void aFailedWriteAfterRecordingWasSetLeavesABegunStartThatARetryFinishes() {
        AtomicInteger writes = new AtomicInteger();
        AtomicInteger failAt = new AtomicInteger(-1);
        var store = FileStateStore.open(dir, Mode.BLUE, CLOCK, (temp, file, bytes) -> {
            if (writes.incrementAndGet() == failAt.get()) {
                throw new IOException("disk full");
            }
            FileStateStore.syncAndRename(temp, file, bytes);
        });
        Controller c = sleeping(controller(store));
        // writes of one start without members: the pending start, the capture state, the clearing of the pending start
        failAt.set(writes.get() + 3);

        assertThrows(StateStore.StateWriteException.class, () -> c.barrier().requestStart("op"));

        assertEquals(CaptureState.RECORDING, capture(c));
        assertNotNull(store.current().controller().pendingCapture());
        assertEquals(List.of(), pushed);
        var cancel = c.barrier().cancel();
        assertEquals(RECORDING, cancel.kind());
        assertNull(store.current().controller().pendingCapture());
        assertEquals(List.of(CaptureState.RECORDING), pushed);
        assertTrue(frozen(c));
    }

    @Test
    void aFailedWriteLeavesNoPendingStart() {
        AtomicBoolean fail = new AtomicBoolean();
        var store = FileStateStore.open(dir, Mode.BLUE, CLOCK, (temp, file, bytes) -> {
            if (fail.get()) {
                throw new IOException("disk full");
            }
            FileStateStore.syncAndRename(temp, file, bytes);
        });
        Controller c = sleeping(controller(store));
        long before = version(c);
        fail.set(true);

        assertThrows(StateStore.StateWriteException.class, () -> c.barrier().requestStart("op"));

        assertNull(store.current().controller().pendingCapture());
        assertEquals(before, version(c));
        assertFalse(frozen(c));
    }

    @Test
    void rulesMustBeAppliedBeforeRecordingBegins() {
        Controller c = sleeping(memory());
        long a = join(c, "a");
        var pending = c.barrier().requestStart("op");
        apply(c, "a", a, 1, pending.version());

        // a rules reload after the freeze is a newer version that the proxy must apply as well
        var s = c.store().current().controller();
        c.store().compareAndSetController(s, new ControllerState(pending.version() + 1, s.pendingCapture(), s.returnBarrier(), s.counterHighWater(),
                s.sessionHighWater(), s.members()));
        rulesRevision.set(pending.version() + 1);

        var waiting = c.barrier().evaluate();
        assertEquals(PENDING, waiting.kind());
        assertEquals(List.of("a"), waiting.blockers());
        apply(c, "a", a, 2, pending.version() + 1);
        assertEquals(RECORDING, c.barrier().evaluate().kind());
        assertEquals("hash", c.store().current().timeline().entries().stream().filter(e -> e.rulesHash() != null).findFirst().orElseThrow().rulesHash(),
                "the recording start keeps the rules in force");
    }

    @Test
    void theFreezeIsReleasedOnlyAfterAPushStartedByTheStopWasAnswered() {
        manual = true;
        Controller c = sleeping(memory());
        long a = join(c, "a");
        var started = c.barrier().requestStart("op");
        apply(c, "a", a, 1, started.version());
        assertEquals(RECORDING, c.barrier().evaluate().kind());
        pushes.get(0).complete(all(CaptureState.RECORDING));

        var stopping = c.barrier().requestStop("op");

        assertEquals(STOPPING, stopping.kind());
        assertEquals(List.of("BLUE", "GREEN"), stopping.blockers(), "no cluster has answered after the stop yet");
        assertEquals(CaptureState.SLEEPING, capture(c), "the clusters are told to stop");
        assertEquals(CaptureState.SLEEPING, pushed.get(pushed.size() - 1));
        assertTrue(frozen(c), "the freeze holds until a cluster answered");
        assertNotNull(stopping.push());

        pushes.get(pushes.size() - 1).complete(all(CaptureState.SLEEPING));
        assertTrue(stopping.push().toCompletableFuture().isDone());
        assertTrue(frozen(c), "the completion only records the answers");
        assertEquals(RELEASED, c.barrier().evaluate().kind());

        assertNull(c.store().current().controller().pendingCapture());
        assertFalse(frozen(c));
        long release = c.store().current().controller().releaseVersion();
        assertTrue(release > started.version());
        assertEquals(List.of("a"), c.barrier().releaseWarnings());
        apply(c, "a", a, 2, release);
        assertEquals(List.of(), c.barrier().releaseWarnings());
    }

    @Test
    void aStaleSleepingAnswerOfAnEarlierPushIsNotEvidenceThatTheStopWorked() {
        manual = true;
        Controller c = sleeping(memory());
        assertEquals(RECORDING, c.barrier().requestStart("op").kind());
        // the first recording push is still in flight when the stop is requested
        var stop = c.barrier().requestStop("op");
        assertEquals(STOPPING, stop.kind());
        assertEquals(2, pushes.size());

        // the earlier push answers late with a SLEEPING report that predates the recording write
        pushes.get(0).complete(all(CaptureState.SLEEPING));
        assertEquals(List.of("BLUE", "GREEN"), c.barrier().blockers());
        assertTrue(frozen(c));

        // BLUE stopped, GREEN still records
        Map<ClusterName, CaptureState> mixed = all(CaptureState.SLEEPING);
        mixed.put(ClusterName.GREEN, CaptureState.RECORDING);
        pushes.get(1).complete(mixed);
        assertEquals(List.of("GREEN"), c.barrier().blockers());
        assertTrue(frozen(c));

        // the stop sends another push, and only its answer releases
        var retry = c.barrier().evaluate();
        assertEquals(STOPPING, retry.kind());
        assertEquals(3, pushes.size());
        pushes.get(2).complete(all(CaptureState.SLEEPING));
        c.barrier().evaluate();
        assertFalse(frozen(c));
    }

    @Test
    void aFailedOrUnansweredStopPushHoldsTheFreezeAndIsRetried() {
        manual = true;
        Controller c = sleeping(memory());
        c.barrier().requestStart("op");
        c.barrier().requestStop("op");

        pushes.get(1).completeExceptionally(new IllegalStateException("unreachable"));
        assertTrue(frozen(c));
        assertEquals(List.of("BLUE", "GREEN"), c.barrier().blockers());

        assertEquals(STOPPING, c.barrier().evaluate().kind());
        assertEquals(3, pushes.size(), "a failed stop push is sent again");
        Map<ClusterName, CaptureState> oneAnswered = new EnumMap<>(ClusterName.class);
        oneAnswered.put(ClusterName.BLUE, CaptureState.SLEEPING);
        pushes.get(2).complete(oneAnswered);
        assertEquals(List.of("GREEN"), c.barrier().blockers(), "a cluster that did not answer is not stopped");
        assertTrue(frozen(c));

        assertEquals(STOPPING, c.barrier().evaluate().kind());
        assertEquals(4, pushes.size());
        pushes.get(3).complete(all(CaptureState.SLEEPING));
        c.barrier().evaluate();
        assertFalse(frozen(c));
    }

    @Test
    void aStopPushInFlightIsNotSentAgainByEvaluate() {
        manual = true;
        Controller c = sleeping(memory());
        c.barrier().requestStart("op");
        c.barrier().requestStop("op");
        c.barrier().evaluate();
        c.barrier().evaluate();
        assertEquals(2, pushes.size());
    }

    @Test
    void aRestartDuringTheStopSendsANewPushAndDoesNotTrustAnOldAnswer() {
        manual = true;
        var first = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        Controller c = sleeping(controller(first));
        c.barrier().requestStart("op");
        c.barrier().requestStop("op");
        int before = pushes.size();

        Controller restarted = controller(FileStateStore.open(dir, Mode.BLUE, CLOCK));
        assertTrue(frozen(restarted));
        assertEquals(CaptureState.SLEEPING, capture(restarted));
        var resumed = restarted.barrier().evaluate();

        assertEquals(STOPPING, resumed.kind());
        assertEquals(before + 1, pushes.size(), "the restarted controller pushes again");
        // an answer of the push before the restart reaches only the old controller
        pushes.get(before - 1).complete(all(CaptureState.SLEEPING));
        assertTrue(frozen(restarted));
        pushes.get(before).complete(all(CaptureState.SLEEPING));
        restarted.barrier().evaluate();
        assertFalse(frozen(restarted));
        assertNull(FileStateStore.open(dir, Mode.BLUE, CLOCK).current().controller().pendingCapture());
    }

    @Test
    void aCrashBetweenThePendingStopAndTheSleepingStateResumesTheStop() {
        Controller c = sleeping(memory());
        assertEquals(RECORDING, c.barrier().requestStart("op").kind());
        var s = c.store().current().controller();
        c.store().compareAndSetController(s, new ControllerState(s.desiredVersion(),
                new ControllerState.PendingCapture(CaptureState.SLEEPING, s.desiredVersion(), CLOCK.instant(), "op"), null, s.counterHighWater(),
                s.sessionHighWater(), s.members()));

        assertEquals(RELEASED, c.barrier().evaluate().kind());
        assertEquals(CaptureState.SLEEPING, capture(c));
    }

    @Test
    void theCompletionOfAStopPushWritesNothingAndAFailedReleaseStrandsNoFuture() {
        manual = true;
        AtomicInteger writes = new AtomicInteger();
        AtomicBoolean fail = new AtomicBoolean();
        var store = FileStateStore.open(dir, Mode.BLUE, CLOCK, (temp, file, bytes) -> {
            writes.incrementAndGet();
            if (fail.get()) {
                throw new IOException("disk full");
            }
            FileStateStore.syncAndRename(temp, file, bytes);
        });
        Controller c = sleeping(controller(store));
        c.barrier().requestStart("op");
        var stop = c.barrier().requestStop("op");
        int before = writes.get();

        pushes.get(pushes.size() - 1).complete(all(CaptureState.SLEEPING));

        assertTrue(stop.push().toCompletableFuture().isDone());
        assertEquals(before, writes.get(), "no file is written by the completion");
        assertTrue(frozen(c));
        fail.set(true);
        assertThrows(StateStore.StateWriteException.class, () -> c.barrier().evaluate());
        assertTrue(frozen(c));
        fail.set(false);
        assertEquals(RELEASED, c.barrier().evaluate().kind(), "the answers are kept, so the retry releases without another push");
        assertEquals(2, pushes.size());
    }

    @Test
    void aFailingPushSeamStrandsNoFuture() {
        Controller c = sleeping(memory());
        c.barrier().requestStart("op");
        ProxyMembership membership = c.membership();
        var failing = new CaptureBarrier(c.store(), membership, rulesRevision::get, () -> "hash", () -> {
            throw new IllegalStateException("no monitor");
        }, state -> true, CLOCK);

        var stop = failing.requestStop("op");

        assertEquals(STOPPING, stop.kind());
        assertTrue(stop.push().toCompletableFuture().isDone());
        assertTrue(frozen(c));
    }

    @Test
    void aCompletionOfAnEarlierStopCannotReleaseTheNextStop() {
        manual = true;
        Controller c = sleeping(memory());
        assertEquals(RECORDING, c.barrier().requestStart("op").kind());
        c.barrier().requestStop("op");
        int firstStop = pushes.size() - 1;
        assertEquals(RECORDING, c.barrier().requestStart("op").kind());
        var second = c.barrier().requestStop("op");
        int secondStop = pushes.size() - 1;
        assertTrue(secondStop > firstStop);

        pushes.get(firstStop).complete(all(CaptureState.SLEEPING));

        assertEquals(STOPPING, c.barrier().evaluate().kind(), "the answer of the first stop is no evidence for the second");
        assertTrue(frozen(c));
        assertEquals(secondStop + 1, pushes.size(), "the second stop's push is still in flight");
        pushes.get(secondStop).complete(all(CaptureState.SLEEPING));
        assertTrue(second.push().toCompletableFuture().isDone());
        assertEquals(RELEASED, c.barrier().evaluate().kind());
        assertFalse(frozen(c));
    }

    @Test
    void aStartDuringAStopWaitsForTheNewFreezeVersion() {
        Controller c = sleeping(memory());
        long a = join(c, "a");
        var started = c.barrier().requestStart("op");
        apply(c, "a", a, 1, started.version());
        c.barrier().evaluate();
        manual = true;
        c.barrier().requestStop("op");

        var restart = c.barrier().requestStart("op");

        assertEquals(PENDING, restart.kind());
        assertEquals(List.of("a"), restart.blockers());
        assertTrue(frozen(c));
        pushes.get(pushes.size() - 1).complete(all(CaptureState.SLEEPING));
        assertTrue(frozen(c), "the answer of the abandoned stop releases nothing");
    }

    @Test
    void theReleaseWarningSurvivesARestartAndClearsOnceTheReleaseIsApplied() {
        var first = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        Controller c = sleeping(controller(first));
        long a = join(c, "a");
        var started = c.barrier().requestStart("op");
        apply(c, "a", a, 1, started.version());
        assertEquals(RECORDING, c.barrier().evaluate().kind());
        var released = c.barrier().requestStop("op");
        assertEquals(RELEASED, released.kind());
        assertEquals(List.of("a"), c.barrier().releaseWarnings());

        Controller restarted = controller(FileStateStore.open(dir, Mode.BLUE, CLOCK));

        assertEquals(released.version(), restarted.store().current().controller().releaseVersion());
        assertEquals(List.of("a"), restarted.barrier().releaseWarnings(), "no report since the restart acknowledges the release");
        long session = restarted.membership().openSession("a", "a-i").value();
        apply(restarted, "a", session, 1, released.version());
        assertEquals(List.of(), restarted.barrier().releaseWarnings());
    }

    // the orchestration that the controller's capture endpoint will use

    private record Refusal(String reason) {
    }

    private CaptureChange<Refusal> change(Controller c, Object boundary, AtomicBoolean refuse, AtomicInteger spillCleared) {
        return new CaptureChange<>(boundary, c.store(), c.barrier(), (current, next) -> {
            assertTrue(Thread.holdsLock(boundary), "the checks run under the state-change boundary");
            return refuse.get() ? Optional.of(new Refusal("draining")) : Optional.empty();
        }, () -> {
            assertTrue(Thread.holdsLock(boundary));
            spillCleared.incrementAndGet();
        });
    }

    @Test
    void aRefusingCheckChangesNothingAndStartsNoPush() {
        Controller c = sleeping(memory());
        join(c, "a");
        var change = change(c, new Object(), new AtomicBoolean(true), new AtomicInteger());

        var outcome = change.change(CaptureState.RECORDING, "op");

        assertTrue(outcome.refused());
        assertNull(c.store().current().controller().pendingCapture());
        assertFalse(frozen(c));
        assertEquals(List.of(), pushed);
    }

    @Test
    void anAcceptedChangeRunsTheBarrierUnderTheBoundaryAndClearsSpillOnSleeping() {
        Controller c = sleeping(memory());
        AtomicInteger spill = new AtomicInteger();
        var change = change(c, new Object(), new AtomicBoolean(), spill);

        var start = change.change(CaptureState.RECORDING, "op");
        assertEquals(RECORDING, start.result().kind());
        assertEquals(0, spill.get());

        var stop = change.change(CaptureState.SLEEPING, "op");
        assertEquals(RELEASED, stop.result().kind());
        assertEquals(1, spill.get());
    }

    @Test
    void resumeReleasesAStopOnceItsPushWasAnswered() {
        manual = true;
        Controller c = sleeping(memory());
        var change = change(c, new Object(), new AtomicBoolean(), new AtomicInteger());
        change.change(CaptureState.RECORDING, "op");
        var stop = change.change(CaptureState.SLEEPING, "op");
        assertEquals(STOPPING, stop.result().kind());

        pushes.get(pushes.size() - 1).complete(all(CaptureState.SLEEPING));
        assertTrue(frozen(c));

        assertEquals(RELEASED, change.resume().result().kind());
        assertFalse(frozen(c));
    }

    @Test
    void aPendingStartThatACheckNowRefusesIsCancelledButABegunOneIsNot() {
        Controller c = sleeping(memory());
        long a = join(c, "a");
        AtomicBoolean refuse = new AtomicBoolean();
        var change = change(c, new Object(), refuse, new AtomicInteger());
        var pending = change.change(CaptureState.RECORDING, "op");
        assertEquals(PENDING, pending.result().kind());
        apply(c, "a", a, 1, pending.result().version());

        refuse.set(true);
        var cancelled = change.resume();

        assertTrue(cancelled.refused());
        assertEquals(CANCELLED, cancelled.result().kind());
        assertEquals(List.of(), pushed);

        refuse.set(false);
        var again = change.change(CaptureState.RECORDING, "op");
        apply(c, "a", a, 2, again.result().version());
        assertEquals(RECORDING, change.resume().result().kind());
        refuse.set(true);
        assertEquals(RECORDING, change.resume().result().kind(), "once recording began the check cannot cancel it");
    }
}
