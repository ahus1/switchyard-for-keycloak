// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;

import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CloneBarrierAnswer;
import org.keycloak.switchyard.proxy.common.CacheClusterSummary;

/**
 * Decides when the active cluster may persist the clone-ready marker for the current recording epoch, and drives it: the confirmations of every
 * known member, the database barrier, a revalidation of the confirmations and the conditional marker write (R-CAP-26, R-CAP-31).
 * Elapsed time never substitutes for a missing or stale report of a known member, a missing cache cluster, a conflicting view or a node that
 * does not record the epoch; only the no-view fallback waits for time, one capture refresh interval from wake (R-CAP-13, R-CAP-17).
 * A new epoch resets everything. The marker is a fresh UUID per epoch that every retry of its write reuses, so a retry is identical.
 * Staged until T-432, which calls {@link #step} from the controller's capture loop and shows the {@link Readiness} in the status (R-STA-42).
 */
public final class CloneBarrier {

    /** The controller's view of the active cluster's database: the barrier's polls and the conditional marker write. */
    public interface Database {
        /** Polls the barrier; the first poll for an epoch samples it, a restart resumes it. */
        CompletionStage<CloneBarrierAnswer> poll(String epoch);

        /** Writes the marker if the barrier is open, and answers what the cluster did. */
        CompletionStage<CloneBarrierAnswer> mark(String epoch, String marker);
    }

    public enum Phase {
        WAITING_FOR_MEMBERS, WAITING_FOR_NO_VIEW_INTERVAL, WAITING_FOR_DATABASE, MARKING, READY, REFUSED
    }

    /**
     * What the status shows (R-STA-42).
     *
     * @param phase                    how far the cluster is from clone-ready; only {@code READY} permits advising the operator to clone
     * @param confirmed                the known members that confirm the epoch
     * @param known                    the known members; {@code null} while the membership is unknown
     * @param reasons                  why it waits or refuses, naming the members, cache clusters, views and drains
     * @param fallback                 whether nodes report no transport view, so the wait for a refresh interval applies
     * @param verified                 whether the marker waited for the database's commits; {@code null} until it is stored
     * @param databaseWaitedMillis     how long the barrier has waited; {@code null} before the first poll
     * @param oldestTransactionMillis  the age of the oldest transaction that holds the barrier, when known
     */
    public record Readiness(Phase phase, int confirmed, Integer known, List<String> reasons, boolean fallback, Boolean verified, Long databaseWaitedMillis,
            Long oldestTransactionMillis) {
        public Readiness {
            reasons = List.copyOf(reasons);
        }

        public boolean ready() {
            return phase == Phase.READY;
        }
    }

    private record Check(boolean membersComplete, boolean fallbackPending, int confirmed, Integer known, boolean fallback, List<String> reasons) {
    }

    private final Clock clock;
    private final Database database;
    private final Instant started;

    private String epoch;
    private final Map<String, Instant> firstConfirmed = new TreeMap<>();
    private String marker;
    private CloneBarrierAnswer.Phase barrier;
    private Instant firstPoll;
    private Long sampledAt;
    private Long oldestMillis;
    private Boolean verified;
    private String refusal;
    private Check last = new Check(false, false, 0, null, false, List.of());

    public CloneBarrier(Clock clock, Database database) {
        this.clock = clock;
        this.database = database;
        this.started = clock.instant();
    }

    /** When the member first confirmed the current epoch, by the controller's clock; the barrier starts after the last of them. */
    public synchronized Map<String, Instant> firstConfirmations() {
        return Map.copyOf(firstConfirmed);
    }

    /** The marker that the current epoch's writes carry, or {@code null} before the first write. */
    public synchronized String marker() {
        return marker;
    }

    /** The readiness now, from the reports; it polls and writes nothing. */
    public synchronized Readiness evaluate(String epoch, Instant wakeAt, List<NodeReports.Entry> active) {
        reset(epoch);
        if (verified == null && refusal == null) {
            last = check(wakeAt, active);
        }
        return readiness();
    }

    /** Adopts a marker that the cluster's stored record already holds for the epoch; the marker is durable evidence, so no confirmation is needed. */
    public synchronized Readiness adopt(String epoch, CaptureRecord state) {
        reset(epoch);
        adoptIfStored(state);
        return readiness();
    }

    /**
     * Advances as far as the evidence allows: the confirmations, the barrier's poll, a revalidation against the reports as they are then and the
     * marker write. The reports come from a supplier so the revalidation reads them again after the poll. A failed call keeps the cluster not ready
     * and the next step retries it.
     *
     * @param wakeAt when the epoch's wake was committed; {@code null} when unknown after a restart, so the no-view wait counts from the controller's start
     */
    public CompletionStage<Readiness> step(String epoch, Instant wakeAt, Supplier<List<NodeReports.Entry>> active) {
        synchronized (this) {
            reset(epoch);
            if (verified != null || refusal != null) {
                return CompletableFuture.completedFuture(readiness());
            }
            last = check(wakeAt, active.get());
            if (!last.membersComplete()) {
                return CompletableFuture.completedFuture(readiness());
            }
            if (barrier != null) {
                return mark(wakeAt, active);
            }
        }
        CompletionStage<CloneBarrierAnswer> poll;
        try {
            poll = database.poll(epoch);
        } catch (RuntimeException e) {
            return CompletableFuture.completedFuture(failed("barrier poll failed", e));
        }
        return poll.handle((answer, e) -> {
            if (e != null) {
                return CompletableFuture.completedFuture(failed("barrier poll failed", e));
            }
            synchronized (this) {
                if (!epoch.equals(this.epoch)) {
                    return CompletableFuture.completedFuture(readiness());
                }
                if (adoptIfStored(answer.state())) {
                    return CompletableFuture.completedFuture(readiness());
                }
                switch (answer.phase()) {
                    case WAITING -> {
                        waiting(answer);
                        return CompletableFuture.completedFuture(readiness());
                    }
                    case REFUSED -> {
                        refusal = "the active cluster refused the barrier: it does not record the epoch as its original active source or holds another marker";
                        return CompletableFuture.completedFuture(readiness());
                    }
                    default -> {
                        barrier = answer.phase();
                        sampledAt = answer.sampledAt() != null ? answer.sampledAt() : sampledAt;
                        return mark(wakeAt, active);
                    }
                }
            }
        }).thenCompose(s -> s);
    }

    private CompletionStage<Readiness> mark(Instant wakeAt, Supplier<List<NodeReports.Entry>> active) {
        String epoch;
        String marker;
        synchronized (this) {
            // the evidence is checked again right before the write; if it is gone the barrier stays open and the next step comes back here
            last = check(wakeAt, active.get());
            if (!last.membersComplete() || last.fallbackPending()) {
                return CompletableFuture.completedFuture(readiness());
            }
            epoch = this.epoch;
            marker = this.marker == null ? (this.marker = UUID.randomUUID().toString()) : this.marker;
        }
        CompletionStage<CloneBarrierAnswer> write;
        try {
            write = database.mark(epoch, marker);
        } catch (RuntimeException e) {
            return CompletableFuture.completedFuture(failed("marker write failed", e));
        }
        String written = marker;
        return write.handle((answer, e) -> {
            if (e != null) {
                return failed("marker write failed", e);
            }
            synchronized (this) {
                if (!epoch.equals(this.epoch)) {
                    return readiness();
                }
                switch (answer.phase()) {
                    case OPEN, UNVERIFIED -> {
                        CaptureRecord state = answer.state();
                        if (state != null && written.equals(state.cloneMarker())) {
                            verified = Boolean.TRUE.equals(state.cloneVerified());
                        } else {
                            refusal = "the active cluster answered without storing this marker";
                        }
                    }
                    case WAITING -> {
                        barrier = null;
                        waiting(answer);
                    }
                    case REFUSED -> refusal = "the active cluster refused the marker: wrong epoch, not the original active source, or another marker is stored";
                }
                return readiness();
            }
        });
    }

    private void waiting(CloneBarrierAnswer answer) {
        if (firstPoll == null) {
            firstPoll = clock.instant();
        }
        sampledAt = answer.sampledAt() != null ? answer.sampledAt() : sampledAt;
        oldestMillis = answer.oldestMillis();
    }

    private boolean adoptIfStored(CaptureRecord state) {
        if (state != null && state.cloneMarker() != null && epoch.equals(state.recordingEpoch())) {
            marker = state.cloneMarker();
            verified = Boolean.TRUE.equals(state.cloneVerified());
            return true;
        }
        return false;
    }

    private synchronized Readiness failed(String what, Throwable e) {
        Throwable cause = e instanceof java.util.concurrent.CompletionException && e.getCause() != null ? e.getCause() : e;
        var reasons = new ArrayList<>(last.reasons());
        reasons.add(what + ": " + cause);
        return build(readiness().phase(), reasons);
    }

    private void reset(String epoch) {
        if (epoch.equals(this.epoch)) {
            return;
        }
        this.epoch = epoch;
        firstConfirmed.clear();
        marker = null;
        barrier = null;
        firstPoll = null;
        sampledAt = null;
        oldestMillis = null;
        verified = null;
        refusal = null;
        last = new Check(false, false, 0, null, false, List.of());
    }

    private Readiness readiness() {
        Phase phase;
        var reasons = new ArrayList<>(last.reasons());
        if (verified != null) {
            phase = Phase.READY;
            reasons.clear();
        } else if (refusal != null) {
            phase = Phase.REFUSED;
            reasons.add(refusal);
        } else if (!last.membersComplete()) {
            phase = Phase.WAITING_FOR_MEMBERS;
        } else if (barrier == null) {
            phase = Phase.WAITING_FOR_DATABASE;
            if (firstPoll != null) {
                reasons.add("a transaction older than the barrier's sample is still in progress");
            }
        } else if (last.fallbackPending()) {
            phase = Phase.WAITING_FOR_NO_VIEW_INTERVAL;
            reasons.add("nodes report no transport view, so one capture refresh interval from wake must pass");
        } else {
            phase = Phase.MARKING;
        }
        return build(phase, reasons);
    }

    private Readiness build(Phase phase, List<String> reasons) {
        Long waited = null;
        if (firstPoll != null || sampledAt != null) {
            long from = sampledAt != null ? sampledAt : firstPoll.toEpochMilli();
            waited = Math.max(0, clock.millis() - from);
        }
        return new Readiness(phase, last.confirmed(), last.known(), reasons, last.fallback(), verified, waited, phase == Phase.WAITING_FOR_DATABASE ? oldestMillis : null);
    }

    private Check check(Instant wakeAt, List<NodeReports.Entry> entries) {
        Instant now = clock.instant();
        var reasons = new ArrayList<String>();
        var departing = new TreeSet<String>();
        entries.stream().filter(e -> e.report().departing()).forEach(e -> departing.add(e.report().nodeName()));
        var kept = new TreeMap<String, NodeReports.Entry>();
        for (var e : NodeReports.members(entries)) {
            if (!e.report().departing()) {
                kept.put(e.report().nodeName(), e);
            }
        }

        for (CacheClusterSummary summary : NodeReports.summary(entries)) {
            if (summary.name() != null && !summary.reporting()) {
                reasons.add("cache cluster " + summary.name() + " does not report; its members are " + summary.notReporting());
            } else if (summary.split()) {
                reasons.add("the views of cache cluster " + (summary.name() == null ? "(none)" : summary.name()) + " conflict");
            }
        }

        Set<String> required = new TreeSet<>(kept.keySet());
        kept.values().stream().filter(e -> !e.silent()).forEach(e -> {
            if (e.report().view() != null) {
                required.addAll(e.report().view().members());
            }
        });
        required.removeAll(departing);

        int confirmed = 0;
        for (String name : required) {
            var entry = kept.get(name);
            if (entry == null) {
                reasons.add("member " + name + " does not report");
                firstConfirmed.remove(name);
                continue;
            }
            if (entry.silent()) {
                reasons.add("member " + name + " has stopped reporting");
                firstConfirmed.remove(name);
                continue;
            }
            var recording = entry.report().recording();
            String problem = null;
            if (recording == null) {
                problem = "member " + name + " does not report recording";
            } else if (recording.epoch() == null) {
                problem = "member " + name + " does not record";
            } else if (!epoch.equals(recording.epoch())) {
                problem = "member " + name + " records another epoch";
            } else if (!recording.bootstrapped()) {
                problem = "member " + name + " has not finished its bootstrap";
            } else if (recording.confirmedEpoch() == null) {
                problem = "member " + name + " waits for " + recording.waitingTransactions() + " open transactions"
                        + (recording.oldestWaitingMillis() == null ? "" : ", the oldest " + recording.oldestWaitingMillis() + " ms old");
            } else if (!epoch.equals(recording.confirmedEpoch())) {
                problem = "member " + name + " confirms another epoch";
            }
            if (problem == null) {
                firstConfirmed.putIfAbsent(name, now);
                confirmed++;
            } else {
                firstConfirmed.remove(name);
                reasons.add(problem);
            }
        }

        var noView = kept.values().stream().filter(e -> e.report().cacheCluster() == null || e.report().view() == null || e.report().view().id() == null).toList();
        boolean fallback = !noView.isEmpty();
        boolean pending = false;
        if (fallback) {
            long interval = noView.stream().mapToLong(e -> e.report().refreshIntervalMillis()).max().orElse(0);
            pending = now.isBefore((wakeAt != null ? wakeAt : started).plusMillis(interval));
        }

        Integer known = kept.isEmpty() ? null : required.size();
        if (known == null) {
            reasons.add("membership unknown: no node reports");
        }
        return new Check(reasons.isEmpty(), pending, confirmed, known, fallback, reasons);
    }
}
