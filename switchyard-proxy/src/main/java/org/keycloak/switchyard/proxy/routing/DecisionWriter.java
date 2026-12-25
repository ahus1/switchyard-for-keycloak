// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.LongFunction;
import java.util.function.Supplier;

import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DecisionAnswer;
import org.keycloak.switchyard.common.RoutingDecision;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.state.DecisionRecord;
import org.keycloak.switchyard.proxy.state.DecisionRecord.Kind;
import org.keycloak.switchyard.proxy.state.DecisionRecord.Proposal;
import org.keycloak.switchyard.proxy.state.StateStore;

/**
 * Commits each routing decision at its cluster before the controller publishes it (R-PRX-157, R-PRX-161, D-360).
 * A transition persists its complete proposal with a generation above every committed and attempted one, commits it at its site, persists the
 * settled decision, publishes it and only then copies it best-effort to the other cluster; a wake is never copied, so no standby adopts an
 * epoch from a copy (R-CAP-25, R-CAP-27).
 * An uncertain commit keeps the proposal and blocks every later transition but a cancellation until {@link #resolve()} settles or abandons it by
 * a fresh read of its site; a cancellation commits above even the uncertain generation on the return cluster (R-PRX-161).
 * No lock is held over a remote call, and an answer whose proposal has been replaced since changes nothing (R-PRX-158).
 * A refusal raises the attempted generation to the one the site holds, so the next proposal can outrank it.
 */
public final class DecisionWriter {

    private static final Logger LOG = Logger.getLogger(DecisionWriter.class);

    /** Where a decision is sent: its commit site, or the other cluster as a best-effort copy. */
    public enum Site {
        COMMIT,
        COPY;

        /** The value of the {@code site} query parameter. */
        public String wireValue() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** Talks to a cluster's decision route; a failed stage means that the outcome is unknown. */
    public interface Committer {

        CompletionStage<DecisionAnswer> commit(ClusterName cluster, RoutingDecision decision, Site site);

        /** The decision the cluster stores, read fresh; empty if it stores none. */
        CompletionStage<Optional<CaptureRecord>> read(ClusterName cluster);

        /**
         * Fences {@code generation} on the cluster, so that no commit or copy at or below it is stored any more, and reads the decision it stores
         * afterwards; empty if it stores none (R-PRX-163).
         */
        CompletionStage<Optional<CaptureRecord>> fence(ClusterName cluster, long generation);
    }

    /** Publishes a settled decision to the proxies; called after it is persisted and before it is copied. */
    @FunctionalInterface
    public interface Publisher {
        void publish(Kind kind, RoutingDecision decision);
    }

    /** The restrictive proxy freeze that a wake stages before it commits (R-CAP-25). */
    public interface Freeze {

        /** Stages the freeze; completes once every known proxy acknowledged it. */
        CompletionStage<Void> stage();

        /** Restores the freeze policy from before the staging, after the wake was definitely not committed. */
        void restore();
    }

    public enum Status {
        /** The decision is committed, persisted and published. */
        COMMITTED,
        /** A decision is committed already and nothing changed, so no generation was used. */
        UNCHANGED,
        /** The site refused the decision; nothing was published. */
        REFUSED,
        /** The commit's outcome is unknown; the proposal is kept and nothing is published until {@link #resolve()} settles it. */
        UNCERTAIN,
        /** An uncertain proposal blocks the transition; only a cancellation may pass it. */
        BLOCKED,
        /** A later proposal replaced this one, so its answer changed nothing. */
        SUPERSEDED,
        /** The wake's freeze was not acknowledged, so nothing was proposed and the freeze policy is restored. */
        ABORTED,
        /** A cluster already holds a decision that this controller does not know, so it is no first use; restart recovery decides (T-427). */
        HELD
    }

    /**
     * The outcome of a transition.
     *
     * @param decision the decision proposed, or {@code null} if none was
     * @param held what the site holds after a refusal, or the decision a cluster holds already; otherwise {@code null}
     */
    public record Result(Status status, RoutingDecision decision, CaptureRecord held) {
    }

    private final StateStore store;
    private final Committer committer;
    private final Publisher publisher;
    private final Supplier<String> ids;

    public DecisionWriter(StateStore store, Committer committer, Publisher publisher) {
        this(store, committer, publisher, () -> UUID.randomUUID().toString());
    }

    DecisionWriter(StateStore store, Committer committer, Publisher publisher, Supplier<String> ids) {
        this.store = Objects.requireNonNull(store);
        this.committer = Objects.requireNonNull(committer);
        this.publisher = Objects.requireNonNull(publisher);
        this.ids = Objects.requireNonNull(ids);
    }

    /**
     * The decision that a controller file from before decisions restores: sleeping on the serving cluster on the stored route.
     * Such a controller is upgraded while sleeping and not draining, as its file holds no epoch to continue a cycle with.
     *
     * @throws IllegalStateException if the file records or drains
     */
    public static RoutingDecision restored(StateStore.State state) {
        if (state.capture() == CaptureState.RECORDING || state.mode().draining()) {
            throw new IllegalStateException("The state file records or drains in mode " + state.mode()
                    + ", so it holds no epoch to continue; upgrade the controller while Switchyard sleeps and no drain runs");
        }
        return new RoutingDecision(0, state.mode() == Mode.GREEN ? ClusterName.GREEN : ClusterName.BLUE, CaptureState.SLEEPING, state.route(), null,
                null, null, null);
    }

    /**
     * Publishes the first decision once (R-PRX-157, R-TST-41): after a decision is committed a repeated publication changes nothing and uses no
     * generation. Without a decision it commits {@code restored}, the route a controller file from before decisions holds, or otherwise the
     * {@code configured} sleeping destination, but only on proven first use: the configured original source answers that it stores none, and the
     * peer, if it answers, stores none either (A-98, R-PRX-29).
     *
     * @param restored the route of {@link #restored(StateStore.State)} without its generation, or {@code null} for a new controller file
     */
    public CompletionStage<Result> initialize(RoutingDecision restored, ClusterName configured, CaptureRoute route) {
        DecisionRecord current = store.decisions();
        if (current.proposal() != null) {
            return resolve();
        }
        if (current.committed() != null) {
            return CompletableFuture.completedFuture(new Result(Status.UNCHANGED, current.committed(), null));
        }
        if (restored != null) {
            return propose(Kind.INITIAL, restored.destination(), generation -> withGeneration(restored, generation));
        }
        RoutingDecision first = new RoutingDecision(0, configured, CaptureState.SLEEPING, route, null, null, null, null);
        // the original source must answer; the peer only adds contrary evidence, as it may not be installed yet (A-98, R-PRX-29)
        CompletableFuture<Optional<CaptureRecord>> peer = committer.read(configured.peer()).toCompletableFuture()
                .exceptionally(failure -> Optional.empty());
        return committer.read(configured).thenCombine(peer, (original, other) -> original.or(() -> other))
                .handle((held, failure) -> {
                    if (failure != null) {
                        return CompletableFuture.completedFuture(new Result(Status.UNCERTAIN, null, null));
                    }
                    if (held.isPresent()) {
                        return CompletableFuture.completedFuture(new Result(Status.HELD, null, held.get()));
                    }
                    return propose(Kind.INITIAL, configured, generation -> withGeneration(first, generation));
                }).thenCompose(stage -> stage);
    }

    /** Wakes the serving cluster: stages the freeze, waits for it, then commits recording with a fresh epoch (R-CAP-25). */
    public CompletionStage<Result> wake(ClusterName serving, CaptureRoute route, Freeze freeze) {
        if (store.decisions().proposal() != null) {
            return CompletableFuture.completedFuture(new Result(Status.BLOCKED, null, null));
        }
        String epoch = ids.get();
        return freeze.stage().handle((acknowledged, failure) -> failure).thenCompose(failure -> {
            if (failure != null) {
                freeze.restore();
                return CompletableFuture.completedFuture(new Result(Status.ABORTED, null, null));
            }
            return propose(Kind.WAKE, serving, generation -> new RoutingDecision(generation, serving, CaptureState.RECORDING, route, epoch, null, null, null))
                    .thenApply(result -> {
                        // a definite abort restores the policy, an uncertain commit keeps the freeze until it is resolved
                        if (result.status() == Status.REFUSED || result.status() == Status.BLOCKED) {
                            freeze.restore();
                        }
                        return result;
                    });
        });
    }

    /** Commits a drain's entry, deadline change, closing or completion on its target (R-PRX-157). */
    public CompletionStage<Result> drain(ClusterName target, LongFunction<RoutingDecision> decision) {
        return propose(Kind.DRAIN, target, decision);
    }

    /** Changes the route or the serving cluster outside a wake, a drain, a cancellation and a sleep, on the serving cluster (R-PRX-111). */
    public CompletionStage<Result> route(ClusterName serving, LongFunction<RoutingDecision> decision) {
        return propose(Kind.ROUTE, serving, decision);
    }

    /**
     * Records a decision that restart recovery adopted from the clusters as settled, without committing it again (R-PRX-158, R-PRX-160); returns
     * whether it did, which it does only while the controller knows no decision.
     */
    public synchronized boolean adopt(RoutingDecision decision, ClusterName site) {
        DecisionRecord before = store.decisions();
        if (before.committed() != null || before.proposal() != null) {
            return false;
        }
        return store.compareAndSetDecisions(before,
                new DecisionRecord(decision, site, Math.max(before.attempted(), decision.generation()), null));
    }

    /** Ends recording on the serving cluster, naming the ended epoch so a delayed sleep cannot end a later cycle (R-CAP-28). */
    public CompletionStage<Result> sleep(ClusterName serving, CaptureRoute route, String endedEpoch) {
        return propose(Kind.SLEEP, serving,
                generation -> new RoutingDecision(generation, serving, CaptureState.SLEEPING, route, null, null, null, null, endedEpoch));
    }

    /** Cancels on the return cluster above every committed and attempted generation, also above an uncertain one (R-PRX-161). */
    public CompletionStage<Result> cancel(ClusterName returnCluster, LongFunction<RoutingDecision> decision) {
        return start(Kind.CANCEL, returnCluster, decision, true);
    }

    /**
     * Settles an uncertain proposal by fencing its generation on its site and reading the site in the same step (R-PRX-161, R-PRX-163): stored
     * there, it is settled, published and copied; otherwise it is abandoned, never committed again, and the fence refuses its commit should it
     * arrive later. A read alone could not tell a lost commit from a delayed one. So a restart never resumes a merely proposed transition
     * (R-PRX-158). A fence without an answer leaves the proposal uncertain. The caller restores the freeze policy after an abandoned {@link Kind#WAKE}.
     */
    public CompletionStage<Result> resolve() {
        Proposal proposal = store.decisions().proposal();
        if (proposal == null) {
            DecisionRecord current = store.decisions();
            return CompletableFuture.completedFuture(new Result(Status.UNCHANGED, current.committed(), null));
        }
        return committer.fence(proposal.site(), proposal.decision().generation()).handle((held, failure) -> {
            if (failure != null) {
                return new Result(Status.UNCERTAIN, proposal.decision(), null);
            }
            CaptureRecord stored = held.orElse(null);
            if (stored != null && stores(stored, proposal.decision())) {
                return settled(proposal, new DecisionAnswer(DecisionAnswer.Outcome.IDENTICAL, stored), null);
            }
            return settled(proposal, new DecisionAnswer(DecisionAnswer.Outcome.STALE, stored), null);
        });
    }

    /** Whether {@code held} is {@code decision} as its commit site stores it. */
    static boolean stores(CaptureRecord held, RoutingDecision decision) {
        return held.generation() != null && held.generation() == decision.generation() && held.destination() == decision.destination()
                && held.state() == decision.captureState() && held.route() == decision.route()
                && Objects.equals(held.recordingEpoch(), decision.recordingEpoch()) && Objects.equals(held.drainPhase(), decision.drainPhase())
                && held.drainFrom() == decision.drainFrom() && Objects.equals(held.drainDeadline(), decision.drainDeadline());
    }

    private CompletionStage<Result> propose(Kind kind, ClusterName site, LongFunction<RoutingDecision> decision) {
        return start(kind, site, decision, false);
    }

    private CompletionStage<Result> start(Kind kind, ClusterName site, LongFunction<RoutingDecision> decision, boolean passUncertain) {
        Proposal proposal;
        synchronized (this) {
            DecisionRecord before = store.decisions();
            if (before.proposal() != null && !passUncertain) {
                return CompletableFuture.completedFuture(new Result(Status.BLOCKED, null, null));
            }
            long generation = before.nextGeneration();
            RoutingDecision next = decision.apply(generation);
            if (next.generation() != generation) {
                throw new IllegalArgumentException("The decision must use generation " + generation);
            }
            proposal = new Proposal(ids.get(), kind, next, site);
            if (!store.compareAndSetDecisions(before, before.propose(proposal))) {
                throw new IllegalStateException("The decisions changed outside the decision writer");
            }
        }
        return commit(proposal);
    }

    private CompletionStage<Result> commit(Proposal proposal) {
        return committer.commit(proposal.site(), proposal.decision(), Site.COMMIT).handle((answer, failure) -> settled(proposal, answer, failure));
    }

    private Result settled(Proposal proposal, DecisionAnswer answer, Throwable failure) {
        synchronized (this) {
            DecisionRecord before = store.decisions();
            if (!proposal.equals(before.proposal())) {
                return new Result(Status.SUPERSEDED, proposal.decision(), null);
            }
            if (failure != null || answer == null || answer.outcome() == null) {
                LOG.warnf("The commit of routing generation %d on %s has an unknown outcome, so nothing is published until it is resolved: %s",
                        proposal.decision().generation(), proposal.site(), failure);
                return new Result(Status.UNCERTAIN, proposal.decision(), null);
            }
            if (!answer.outcome().stored()) {
                LOG.warnf("%s refused routing generation %d as %s; it holds generation %s", proposal.site(), proposal.decision().generation(),
                        answer.outcome(), answer.state() == null ? null : answer.state().generation());
                DecisionRecord abandoned = before.abandon();
                if (answer.state() != null && answer.state().generation() != null && answer.state().generation() > abandoned.attempted()) {
                    abandoned = new DecisionRecord(abandoned.committed(), abandoned.committedAt(), answer.state().generation(), null);
                }
                store.compareAndSetDecisions(before, abandoned);
                return new Result(Status.REFUSED, proposal.decision(), answer.state());
            }
            store.compareAndSetDecisions(before, before.settle(proposal));
        }
        publisher.publish(proposal.kind(), proposal.decision());
        if (proposal.kind() != Kind.WAKE) {
            copy(proposal);
        }
        return new Result(Status.COMMITTED, proposal.decision(), null);
    }

    private void copy(Proposal proposal) {
        ClusterName other = proposal.site().peer();
        committer.commit(other, proposal.decision(), Site.COPY).whenComplete((answer, failure) -> {
            if (failure != null || answer == null || answer.outcome() == null || !answer.outcome().stored()) {
                LOG.debugf("The copy of routing generation %d to %s did not store it: %s", proposal.decision().generation(), other,
                        failure != null ? failure : answer == null ? null : answer.outcome());
            }
        });
    }

    private static RoutingDecision withGeneration(RoutingDecision d, long generation) {
        return new RoutingDecision(generation, d.destination(), d.captureState(), d.route(), d.recordingEpoch(), d.drainPhase(), d.drainFrom(),
                d.drainDeadline(), d.endedEpoch());
    }
}
