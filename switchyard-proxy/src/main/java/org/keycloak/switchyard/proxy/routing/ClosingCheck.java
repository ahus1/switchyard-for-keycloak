// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CutPage.Blocker;
import org.keycloak.switchyard.common.CutTaken;
import org.keycloak.switchyard.common.LogValues;
import org.keycloak.switchyard.proxy.common.StatusCode;

/**
 * The check of the drained-from source before the closing step completes (R-PRX-159, R-PRX-44, R-PRX-45): once the proxies acknowledged the closing step
 * and its requests in flight ended, it takes one fixed cut of the drained-from source, without a backlog limit, and walks it against the current
 * incarnation of the target's queue until no member is outstanding without the queue having admitted it.
 * <p>
 * The closing step's tick polls it under the controller's state-change boundary, so it never waits: a poll starts a take or a walk and answers with the
 * latest verdict. A clear verdict holds only for a walk that began while nothing else held the closing step, against the queue incarnation that is still
 * current and with no failed attempt unacknowledged, so the walk is repeated before completion when anything changed since (R-PRX-154). Neither
 * {@code force} nor a deadline skips it: while blocked or unanswered the step stays in closing and reports the source, the blocker and the next action,
 * and it can be cancelled, which invalidates the cut. Staged until T-432 wires it to {@code CutoverRun}.
 */
public final class ClosingCheck {

    private static final Logger LOG = Logger.getLogger(ClosingCheck.class);

    /** What the check waits for. */
    public enum Waiting {
        /** The proxies have not acknowledged the closing step or requests to the drained-from cluster are in flight, so the cut is not taken yet. */
        REQUESTS,
        /** The cut is being taken or its first walk is running. */
        CHECKING,
        /** An outstanding member of the cut has not been admitted by the target's queue. */
        BLOCKED,
        /** The blockers did not fit the pages that a walk reads. */
        INCOMPLETE,
        /** The source did not answer the take or a page. */
        UNAVAILABLE,
        /** The source does not record the switch's epoch. */
        EPOCH,
        /** The source has failed attempts that it has not acknowledged (R-DLV-32). */
        NEGATIVE_PENDING
    }

    /**
     * The check's answer: clear when {@code waiting} is null, otherwise what holds the closing step.
     *
     * @param count  the unacknowledged failed attempts, for {@code NEGATIVE_PENDING}
     * @param reason why the source did not answer, for {@code UNAVAILABLE}
     */
    public record Verdict(Waiting waiting, ClusterName source, Blocker blocker, Long count, String reason) {

        static final Verdict CLEAR = new Verdict(null, null, null, null, null);

        public boolean clear() {
            return waiting == null;
        }

        static Verdict of(Waiting waiting, ClusterName source) {
            return new Verdict(Objects.requireNonNull(waiting), source, null, null, null);
        }

        /** What the operator can do about it, for the status and the log (R-PRX-45). */
        public String nextAction() {
            if (waiting == null) {
                return "nothing: the drained-from cluster has no outstanding change that the controller has not accepted";
            }
            return switch (waiting) {
                case REQUESTS -> "wait for the requests in flight to cluster %s to end".formatted(source);
                case CHECKING -> "wait while the controller checks the outbox of cluster %s".formatted(source);
                case BLOCKED -> ("wait: the outbox entry %s of realm %s on cluster %s has not reached the controller (%s) and retries on its own;"
                        + " if it does not, check the logs of cluster %s and its connection to the controller, or cancel the switch").formatted(
                                LogValues.quote(blocker.obligationId(), 64), LogValues.quote(blocker.realmId(), 64), source, blocker.state(), source);
                case INCOMPLETE -> "wait: cluster %s has more outstanding outbox entries than one check reads, and each check reads them again".formatted(source);
                case UNAVAILABLE -> "make cluster %s reachable and ready for the controller (%s), or cancel the switch".formatted(source,
                        LogValues.quote(String.valueOf(reason), 256));
                case EPOCH -> "check that the nodes of cluster %s record, or cancel the switch".formatted(source);
                case NEGATIVE_PENDING -> ("wait: cluster %s has %d failed deliveries that it has not acknowledged and sends them again;"
                        + " check the controller's logs for why they failed").formatted(source, count);
            };
        }
    }

    /** One closing step's cut and the walks of it. */
    private static final class Run {
        final ClusterName source;
        final String epoch;
        String cutId;
        boolean busy;
        long lastEnd;
        boolean ended;
        /** Bumped whenever something else holds the closing step, so a clear walk counts only if it began after. */
        long generation;
        Verdict verdict;
        long clearGeneration = -1;
        String clearIncarnation;

        Run(ClusterName source, String epoch) {
            this.source = source;
            this.epoch = epoch;
            this.verdict = Verdict.of(Waiting.CHECKING, source);
        }
    }

    private final SwitchEntry.Sources sources;
    private final SwitchEntry.Queues queues;
    private final LongSupplier nanoTime;
    private final Duration retry;
    private final Duration callTimeout;

    private Run run;
    private Verdict logged;

    /**
     * @param retry       the pause before a blocked or failed take or walk runs again
     * @param callTimeout the longest wait for one answer of the source
     */
    public ClosingCheck(SwitchEntry.Sources sources, SwitchEntry.Queues queues, LongSupplier nanoTime, Duration retry, Duration callTimeout) {
        this.sources = sources;
        this.queues = queues;
        this.nanoTime = nanoTime;
        this.retry = retry;
        this.callTimeout = callTimeout;
    }

    /**
     * Advances the check of the drained-from {@code source} and answers its verdict, without waiting.
     *
     * @param waiting what else holds the closing step now, as {@code CutoverCoordination.waitingFor} answers it
     */
    public synchronized Verdict poll(ClusterName source, String epoch, List<StatusCode> waiting) {
        if (run != null && (run.source != source || !run.epoch.equals(epoch))) {
            cancel();
        }
        if (run == null) {
            if (waiting.contains(StatusCode.REQUESTS_IN_FLIGHT)) {
                return report(Verdict.of(Waiting.REQUESTS, source));
            }
            run = new Run(source, epoch);
            take(run);
            walkTaken(run, waiting);
            return report(valid(run) ? Verdict.CLEAR : run.verdict.clear() ? Verdict.of(Waiting.CHECKING, source) : run.verdict);
        }
        Run current = run;
        if (!waiting.isEmpty()) {
            current.generation++;
        }
        int negative = queues.negativePending(source);
        if (negative > 0) {
            current.generation++;
            return report(new Verdict(Waiting.NEGATIVE_PENDING, source, null, (long) negative, null));
        }
        if (valid(current)) {
            return report(Verdict.CLEAR);
        }
        if (!current.busy) {
            // a clear walk is repeated as soon as nothing else holds the step; a blocked or failed one after the pause
            boolean revalidate = current.verdict.clear() && waiting.isEmpty();
            boolean rested = !current.verdict.clear() && (!current.ended || nanoTime.getAsLong() - current.lastEnd >= retry.toNanos());
            if (revalidate || rested) {
                if (current.cutId == null) {
                    take(current);
                    walkTaken(current, waiting);
                } else {
                    walk(current, waiting.isEmpty());
                }
            }
        }
        if (valid(current)) {
            return report(Verdict.CLEAR);
        }
        return report(current.verdict.clear() ? Verdict.of(Waiting.CHECKING, source) : current.verdict);
    }

    // a clear walk counts only if it began while nothing else held the step and the queue it was walked against is still the target's
    private boolean valid(Run current) {
        return run == current && current.verdict.clear() && current.clearGeneration == current.generation
                && Objects.equals(queues.queueId(current.source.peer()), current.clearIncarnation);
    }

    /** Completes the cut once the closing step completed the switch; a failure leaves it to the cleanup. */
    public synchronized void complete() {
        close(run, true);
        run = null;
        logged = null;
    }

    /** Invalidates the cut of a closing step that was cancelled or replaced; a cut whose take still runs is invalidated when it arrives. */
    public synchronized void cancel() {
        close(run, false);
        run = null;
        logged = null;
    }

    // a cut that a take answered at once is walked in the same poll
    private void walkTaken(Run current, List<StatusCode> waiting) {
        if (!current.busy && current.cutId != null && !current.ended) {
            walk(current, waiting.isEmpty());
        }
    }

    private void take(Run current) {
        current.busy = true;
        CompletionStage<CutTaken> take;
        try {
            take = bounded(sources.take(current.source, current.epoch, null));
        } catch (RuntimeException e) {
            take = CompletableFuture.failedFuture(e);
        }
        take.whenComplete((taken, failure) -> taken(current, taken, failure));
    }

    private synchronized void taken(Run current, CutTaken taken, Throwable failure) {
        if (run != current) {
            if (failure == null && taken != null && taken.taken()) {
                close(current.source, taken.cutId(), false);
            }
            return;
        }
        end(current);
        if (failure != null || taken == null) {
            current.verdict = new Verdict(Waiting.UNAVAILABLE, current.source, null, null, String.valueOf(failure));
        } else if (!taken.taken()) {
            current.verdict = Verdict.of(Waiting.EPOCH, current.source);
        } else {
            current.cutId = taken.cutId();
            current.verdict = Verdict.of(Waiting.CHECKING, current.source);
            current.ended = false;
        }
    }

    private void walk(Run current, boolean othersClear) {
        current.busy = true;
        long generation = current.generation;
        String incarnation = queues.queueId(current.source.peer());
        String cutId = current.cutId;
        SourceCutCheck.Pages pages = after -> bounded(sources.page(current.source, cutId, incarnation, after));
        SourceCutCheck.walk(current.source, current.epoch, pages, queues::admitted, SwitchEntry.MAX_PAGES)
                .whenComplete((result, failure) -> walked(current, cutId, othersClear ? generation : -1, incarnation, result, failure));
    }

    private synchronized void walked(Run current, String cutId, long generation, String incarnation, SourceCutCheck.Result result, Throwable failure) {
        if (run != current || !cutId.equals(current.cutId)) {
            return;
        }
        end(current);
        if (failure != null || result == null) {
            current.verdict = new Verdict(Waiting.UNAVAILABLE, current.source, null, null, String.valueOf(failure));
            return;
        }
        switch (result.outcome()) {
            case CLEAR -> {
                current.verdict = Verdict.CLEAR;
                current.clearGeneration = generation;
                current.clearIncarnation = incarnation;
            }
            case BLOCKED -> current.verdict = new Verdict(Waiting.BLOCKED, current.source, result.blocker(), null, null);
            case INCOMPLETE -> current.verdict = Verdict.of(Waiting.INCOMPLETE, current.source);
            case UNAVAILABLE -> current.verdict = new Verdict(Waiting.UNAVAILABLE, current.source, null, null, result.reason());
            case INVALID -> {
                // an administrative removal invalidated the cut: a new one, taken now, still holds every obligation committed before it
                current.cutId = null;
                current.ended = false;
                current.verdict = Verdict.of(Waiting.CHECKING, current.source);
            }
        }
    }

    private void end(Run current) {
        current.busy = false;
        current.ended = true;
        current.lastEnd = nanoTime.getAsLong();
    }

    private void close(Run current, boolean complete) {
        if (current != null && current.cutId != null) {
            close(current.source, current.cutId, complete);
        }
    }

    private void close(ClusterName source, String cutId, boolean complete) {
        CompletionStage<Void> close;
        try {
            close = sources.close(source, cutId, complete);
        } catch (RuntimeException e) {
            close = CompletableFuture.failedFuture(e);
        }
        close.whenComplete((ok, failure) -> {
            if (failure != null) {
                LOG.debugf("Cannot %s the closing cut %s of cluster %s: %s", complete ? "complete" : "invalidate", cutId, source, failure);
            }
        });
    }

    private <T> CompletionStage<T> bounded(CompletionStage<T> call) {
        return call.toCompletableFuture().copy().orTimeout(callTimeout.toNanos(), TimeUnit.NANOSECONDS);
    }

    private Verdict report(Verdict verdict) {
        if (!verdict.equals(logged)) {
            logged = verdict;
            if (verdict.waiting() == Waiting.BLOCKED || verdict.waiting() == Waiting.UNAVAILABLE || verdict.waiting() == Waiting.EPOCH
                    || verdict.waiting() == Waiting.NEGATIVE_PENDING) {
                LOG.warnf("The closing step waits for the drained-from cluster %s: %s", verdict.source(), verdict.nextAction());
            }
        }
        return verdict;
    }
}
