// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DecisionAnswer;
import org.keycloak.switchyard.common.DecisionAnswer.Outcome;
import org.keycloak.switchyard.common.RoutingDecision;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.routing.DecisionWriter.Site;
import org.keycloak.switchyard.proxy.routing.DecisionWriter.Status;
import org.keycloak.switchyard.proxy.state.DecisionRecord;
import org.keycloak.switchyard.proxy.state.InMemoryStateStore;
import org.keycloak.switchyard.proxy.state.StateStore;

class DecisionWriterTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-02T03:04:05Z"), ZoneOffset.UTC);
    private static final ClusterName BLUE = ClusterName.BLUE;
    private static final ClusterName GREEN = ClusterName.GREEN;

    /** A committer whose answers the test completes; commits stay pending until then. */
    private static final class Clusters implements DecisionWriter.Committer {

        record Sent(ClusterName cluster, RoutingDecision decision, Site site, CompletableFuture<DecisionAnswer> answer) {
        }

        final Deque<Sent> sent = new ArrayDeque<>();
        final Map<ClusterName, CompletableFuture<Optional<CaptureRecord>>> reads = new HashMap<>();
        final List<ClusterName> readsMade = new ArrayList<>();

        @Override
        public CompletionStage<DecisionAnswer> commit(ClusterName cluster, RoutingDecision decision, Site site) {
            var answer = new CompletableFuture<DecisionAnswer>();
            sent.add(new Sent(cluster, decision, site, answer));
            return answer;
        }

        @Override
        public CompletionStage<Optional<CaptureRecord>> read(ClusterName cluster) {
            readsMade.add(cluster);
            return reads.computeIfAbsent(cluster, c -> new CompletableFuture<>());
        }

        final List<String> fencesMade = new ArrayList<>();

        /** Answers as a read of the same cluster, which the test completes. */
        @Override
        public CompletionStage<Optional<CaptureRecord>> fence(ClusterName cluster, long generation) {
            fencesMade.add(cluster + "@" + generation);
            return reads.computeIfAbsent(cluster, c -> new CompletableFuture<>());
        }

        Sent next() {
            return sent.removeFirst();
        }
    }

    private final StateStore store = new InMemoryStateStore(Mode.BLUE, CLOCK);
    private final Clusters clusters = new Clusters();
    private final List<RoutingDecision> published = new ArrayList<>();
    private final AtomicInteger ids = new AtomicInteger();
    private final DecisionWriter writer = new DecisionWriter(store, clusters, (kind, decision) -> {
        assertNull(store.decisions().proposal(), "a decision is persisted as settled before it is published");
        published.add(decision);
    }, () -> "id-" + ids.incrementAndGet());

    private static CaptureRecord held(RoutingDecision d) {
        return new CaptureRecord(d.captureState(), 1L, d.route(), d.generation(), d.destination(), d.recordingEpoch(), null, null, null, d.drainPhase(),
                d.drainFrom(), d.drainDeadline());
    }

    private static DecisionAnswer stored(RoutingDecision d) {
        return new DecisionAnswer(Outcome.COMMITTED, held(d));
    }

    private static RoutingDecision drainTo(long generation, ClusterName target) {
        return new RoutingDecision(generation, target, CaptureState.RECORDING, CaptureRoute.PROXY, "epoch", "DRAINING", target.peer(), 99L);
    }

    private static RoutingDecision cancelTo(long generation, ClusterName returning) {
        return new RoutingDecision(generation, returning, CaptureState.RECORDING, CaptureRoute.PROXY, "epoch", null, null, null);
    }

    private Status initializeFresh() {
        var result = writer.initialize(null, BLUE, CaptureRoute.PROXY).toCompletableFuture();
        clusters.reads.get(BLUE).complete(Optional.empty());
        clusters.reads.get(GREEN).complete(Optional.empty());
        var commit = clusters.next();
        commit.answer().complete(stored(commit.decision()));
        clusters.reads.clear();
        return result.join().status();
    }

    // R-PRX-157, R-TST-41: first installation
    @Test
    void aFirstInstallationCommitsTheConfiguredDestinationOnceAfterBothClustersProveFirstUse() {
        var first = writer.initialize(null, BLUE, CaptureRoute.PROXY).toCompletableFuture();
        assertTrue(clusters.sent.isEmpty(), "nothing is proposed before both clusters answered");
        clusters.reads.get(BLUE).complete(Optional.empty());
        clusters.reads.get(GREEN).complete(Optional.empty());

        var commit = clusters.next();
        assertEquals(new RoutingDecision(1, BLUE, CaptureState.SLEEPING, CaptureRoute.PROXY, null, null, null, null), commit.decision());
        assertEquals(Site.COMMIT, commit.site());
        assertEquals(BLUE, commit.cluster());
        assertEquals(commit.decision(), store.decisions().proposal().decision(), "the proposal is persisted before the commit");
        assertTrue(published.isEmpty());
        commit.answer().complete(stored(commit.decision()));

        assertEquals(Status.COMMITTED, first.join().status());
        assertEquals(List.of(commit.decision()), published);
        var copy = clusters.next();
        assertEquals(GREEN, copy.cluster());
        assertEquals(Site.COPY, copy.site());
        copy.answer().completeExceptionally(new RuntimeException("GREEN is down"));

        var repeated = writer.initialize(null, BLUE, CaptureRoute.PROXY).toCompletableFuture().join();
        assertEquals(Status.UNCHANGED, repeated.status());
        assertEquals(1, store.decisions().attempted(), "a repeated publication uses no generation");
        assertTrue(clusters.sent.isEmpty());
    }

    // R-PRX-29: the original source proves first use; the peer may not be installed yet
    @Test
    void anUnreachablePeerDoesNotPreventFirstUse() {
        var first = writer.initialize(null, BLUE, CaptureRoute.PROXY).toCompletableFuture();
        clusters.reads.get(GREEN).completeExceptionally(new RuntimeException("not installed yet"));
        clusters.reads.get(BLUE).complete(Optional.empty());
        var commit = clusters.next();
        commit.answer().complete(stored(commit.decision()));
        assertEquals(Status.COMMITTED, first.join().status());
    }

    // R-PRX-157: a cluster that holds a decision, or an original source that does not answer, is no proof of first use
    @Test
    void aHeldOrUnknownDecisionIsNoFirstUse() {
        var held = writer.initialize(null, BLUE, CaptureRoute.PROXY).toCompletableFuture();
        clusters.reads.get(BLUE).complete(Optional.empty());
        CaptureRecord greenHolds = held(new RoutingDecision(7, GREEN, CaptureState.SLEEPING, CaptureRoute.PROXY, null, null, null, null));
        clusters.reads.get(GREEN).complete(Optional.of(greenHolds));
        assertEquals(new DecisionWriter.Result(Status.HELD, null, greenHolds), held.join());

        clusters.reads.clear();
        var unknown = writer.initialize(null, BLUE, CaptureRoute.PROXY).toCompletableFuture();
        clusters.reads.get(BLUE).completeExceptionally(new RuntimeException("timeout"));
        clusters.reads.get(GREEN).complete(Optional.empty());
        assertEquals(Status.UNCERTAIN, unknown.join().status(), "without the original source there is no proof of first use");
        assertTrue(clusters.sent.isEmpty());
        assertEquals(DecisionRecord.EMPTY, store.decisions());
    }

    // R-TST-41: the retained pre-upgrade controller file restores its route without probing for first use
    @Test
    void aSleepingUpgradeCommitsTheRestoredRouteOnce() {
        store.compareAndSet(Mode.BLUE, Mode.GREEN, "operator");
        RoutingDecision restored = DecisionWriter.restored(store.current());

        var result = writer.initialize(restored, BLUE, CaptureRoute.PROXY).toCompletableFuture();
        var commit = clusters.next();
        assertEquals(new RoutingDecision(1, GREEN, CaptureState.SLEEPING, CaptureRoute.PROXY, null, null, null, null), commit.decision());
        assertEquals(GREEN, commit.cluster());
        assertTrue(clusters.readsMade.isEmpty());
        commit.answer().complete(new DecisionAnswer(Outcome.IDENTICAL, held(commit.decision())));

        assertEquals(Status.COMMITTED, result.join().status());
        assertEquals(Status.UNCHANGED, writer.initialize(restored, BLUE, CaptureRoute.PROXY).toCompletableFuture().join().status());
        assertEquals(1, store.decisions().committed().generation());
    }

    @Test
    void aControllerFileThatRecordsOrDrainsCannotRestoreARoute() {
        store.setCapture(CaptureState.RECORDING, "operator");
        assertThrows(IllegalStateException.class, () -> DecisionWriter.restored(store.current()));
    }

    // R-CAP-25, R-TST-39: the wake stages the freeze, and only a definite abort restores its policy
    @Test
    void aFailedWakeRestoresTheFreezePolicyAndAnUncertainOneRetainsIt() {
        assertEquals(Status.COMMITTED, initializeFresh());
        clusters.sent.clear();
        var restored = new AtomicInteger();
        var acknowledged = new CompletableFuture<Void>();
        var freeze = new DecisionWriter.Freeze() {
            @Override
            public CompletionStage<Void> stage() {
                return acknowledged;
            }

            @Override
            public void restore() {
                restored.incrementAndGet();
            }
        };

        var refused = writer.wake(BLUE, CaptureRoute.PROXY, freeze).toCompletableFuture();
        assertTrue(clusters.sent.isEmpty(), "nothing is committed before the freeze is acknowledged");
        acknowledged.complete(null);
        var wake = clusters.next();
        assertEquals(CaptureState.RECORDING, wake.decision().captureState());
        assertEquals(2, wake.decision().generation());
        wake.answer().complete(new DecisionAnswer(Outcome.CONFLICT, held(wake.decision())));
        assertEquals(Status.REFUSED, refused.join().status());
        assertEquals(1, restored.get());
        assertNull(store.decisions().proposal());

        var uncertain = writer.wake(BLUE, CaptureRoute.PROXY, freeze).toCompletableFuture();
        var retry = clusters.next();
        assertEquals(3, retry.decision().generation(), "a refused generation is never reused");
        retry.answer().completeExceptionally(new RuntimeException("connection reset"));
        assertEquals(Status.UNCERTAIN, uncertain.join().status());
        assertEquals(1, restored.get(), "uncertainty retains the freeze");
        assertEquals(retry.decision(), store.decisions().proposal().decision());
        assertEquals(1, published.size(), "an uncertain wake is not published");

        assertEquals(Status.BLOCKED, writer.sleep(BLUE, CaptureRoute.PROXY, "epoch").toCompletableFuture().join().status());

        var resolved = writer.resolve().toCompletableFuture();
        clusters.reads.get(BLUE).complete(Optional.of(held(retry.decision())));
        assertEquals(Status.COMMITTED, resolved.join().status(), "the site stores it, so a fresh read settles it without another commit");
        assertEquals(retry.decision(), published.getLast());
        assertTrue(clusters.sent.isEmpty(), "a wake is never copied to the standby");
    }

    @Test
    void aWakeWhoseFreezeIsNotAcknowledgedProposesNothing() {
        var restored = new AtomicInteger();
        var result = writer.wake(BLUE, CaptureRoute.PROXY, new DecisionWriter.Freeze() {
            @Override
            public CompletionStage<Void> stage() {
                return CompletableFuture.failedFuture(new RuntimeException("a proxy did not acknowledge"));
            }

            @Override
            public void restore() {
                restored.incrementAndGet();
            }
        }).toCompletableFuture().join();
        assertEquals(Status.ABORTED, result.status());
        assertEquals(1, restored.get());
        assertEquals(DecisionRecord.EMPTY, store.decisions());
    }

    // R-PRX-161, R-TST-39: cancellation outranks an unreachable destination's attempt
    @Test
    void aCancellationOutranksAnUnreachableDestinationsUncertainAttempt() {
        assertEquals(Status.COMMITTED, initializeFresh());
        clusters.sent.clear();

        var drain = writer.drain(GREEN, generation -> drainTo(generation, GREEN)).toCompletableFuture();
        var attempt = clusters.next();
        assertEquals(GREEN, attempt.cluster());

        var cancel = writer.cancel(BLUE, generation -> cancelTo(generation, BLUE)).toCompletableFuture();
        var cancelCommit = clusters.next();
        assertEquals(BLUE, cancelCommit.cluster());
        assertEquals(3, cancelCommit.decision().generation(), "the cancellation commits above the uncertain generation");
        cancelCommit.answer().complete(stored(cancelCommit.decision()));
        assertEquals(Status.COMMITTED, cancel.join().status());
        var copy = clusters.next();
        assertEquals(GREEN, copy.cluster());
        assertEquals(Site.COPY, copy.site());

        attempt.answer().complete(stored(attempt.decision()));
        assertEquals(Status.SUPERSEDED, drain.join().status(), "the late answer of the replaced attempt changes nothing");
        assertEquals(cancelCommit.decision(), store.decisions().committed());
        assertEquals(List.of(cancelCommit.decision()), published.subList(1, published.size()));
        assertEquals(3, store.decisions().attempted());
    }

    // R-PRX-161: a fresh read that shows a higher generation refuses the uncertain proposal
    @Test
    void anUncertainProposalIsRefusedWhenItsSiteHoldsAHigherGeneration() {
        assertEquals(Status.COMMITTED, initializeFresh());
        clusters.sent.clear();
        var drain = writer.drain(GREEN, generation -> drainTo(generation, GREEN)).toCompletableFuture();
        clusters.next().answer().completeExceptionally(new RuntimeException("timeout"));
        assertEquals(Status.UNCERTAIN, drain.join().status());

        var resolved = writer.resolve().toCompletableFuture();
        CaptureRecord higher = held(drainTo(5, GREEN));
        clusters.reads.get(GREEN).complete(Optional.of(higher));
        assertEquals(new DecisionWriter.Result(Status.REFUSED, drainTo(2, GREEN), higher), resolved.join());
        assertNull(store.decisions().proposal());
        assertEquals(1, store.decisions().committed().generation());
        assertTrue(clusters.sent.isEmpty());
    }

    // R-PRX-163: the fence comes before the read, and one without an answer settles nothing
    @Test
    void resolvingFencesTheProposalsGenerationOnItsSiteAndStaysUncertainWithoutAnAnswer() {
        assertEquals(Status.COMMITTED, initializeFresh());
        clusters.sent.clear();
        var drain = writer.drain(GREEN, generation -> drainTo(generation, GREEN)).toCompletableFuture();
        clusters.next().answer().completeExceptionally(new RuntimeException("timeout"));
        assertEquals(Status.UNCERTAIN, drain.join().status());
        int reads = clusters.readsMade.size();

        var unanswered = writer.resolve().toCompletableFuture();
        clusters.reads.remove(GREEN).completeExceptionally(new RuntimeException("timeout"));
        assertEquals(Status.UNCERTAIN, unanswered.join().status());
        assertEquals(drainTo(2, GREEN), store.decisions().proposal().decision(), "the proposal waits for a fence that answers");

        var resolved = writer.resolve().toCompletableFuture();
        clusters.reads.get(GREEN).complete(Optional.of(held(new RoutingDecision(1, BLUE, CaptureState.SLEEPING, CaptureRoute.PROXY, null, null, null,
                null))));
        assertEquals(Status.REFUSED, resolved.join().status());
        assertEquals(List.of("GREEN@2", "GREEN@2"), clusters.fencesMade, "each resolve fences the proposal's generation on its site");
        assertEquals(reads, clusters.readsMade.size(), "a plain read could not tell a lost commit from a delayed one");
        assertNull(store.decisions().proposal());
    }

    // R-PRX-158: a restart never resumes a merely proposed drain entry
    @Test
    void aProposalThatItsSiteDoesNotStoreIsAbandonedAndItsGenerationNeverReused() {
        assertEquals(Status.COMMITTED, initializeFresh());
        clusters.sent.clear();
        var drain = writer.drain(GREEN, generation -> drainTo(generation, GREEN)).toCompletableFuture();
        clusters.next().answer().completeExceptionally(new RuntimeException("timeout"));
        assertEquals(Status.UNCERTAIN, drain.join().status());

        var resolved = writer.resolve().toCompletableFuture();
        clusters.reads.get(GREEN).complete(Optional.of(held(new RoutingDecision(1, BLUE, CaptureState.SLEEPING, CaptureRoute.PROXY, null, null, null,
                null))));
        assertEquals(Status.REFUSED, resolved.join().status());
        assertTrue(clusters.sent.isEmpty(), "the proposal is not committed again");
        assertNull(store.decisions().proposal());
        assertEquals(2, store.decisions().attempted());

        writer.sleep(BLUE, CaptureRoute.PROXY, "epoch");
        assertEquals(3, clusters.next().decision().generation());
    }

    @Test
    void aSleepNamesTheEndedEpochAndIsCopiedToThePeer() {
        assertEquals(Status.COMMITTED, initializeFresh());
        clusters.sent.clear();
        var sleep = writer.sleep(BLUE, CaptureRoute.PROXY, "epoch").toCompletableFuture();
        var commit = clusters.next();
        assertEquals("epoch", commit.decision().endedEpoch());
        commit.answer().complete(stored(commit.decision()));
        assertEquals(Status.COMMITTED, sleep.join().status());
        assertEquals(new Clusters.Sent(GREEN, commit.decision(), Site.COPY, clusters.sent.getFirst().answer()), clusters.next());
    }
}
