// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CutPage;
import org.keycloak.switchyard.common.CutPage.Blocker;
import org.keycloak.switchyard.common.CutTaken;
import org.keycloak.switchyard.common.LogValues;
import org.keycloak.switchyard.proxy.queue.OutcomeLedger;

/**
 * The entry of a cutover or rollback (R-PRX-156, R-PRX-162, D-377): refuses on unacknowledged negative outcomes and on a backlog above the limit,
 * takes a fixed cut on both sources in parallel and walks each with {@link SourceCutCheck} until it is clear: the serving cluster's against the
 * current incarnation of its pinned queue, the other's without, so only what was applied or superseded clears an update of the cluster that is
 * not serving, and a parked group never does (R-APL-41); all within one monotonic deadline that a retake does not restart. A cut that the source invalidates is taken again, and the cuts of a
 * refused entry are invalidated. With {@code force} the limit and the wait for blockers are skipped, and the blockers left in the cuts are logged; the
 * epoch, the sources' answers and negative outcomes are never skipped (R-PRX-154, R-DLV-32). The cuts are taken after the sources acknowledged the
 * handover from the direct route, so they also hold the work that the direct route committed before (R-CAP-11).
 */
public final class SwitchEntry {

    private static final Logger LOG = Logger.getLogger(SwitchEntry.class);

    /** The pages a walk reads at most, of up to 1,000 blocking groups each. */
    static final int MAX_PAGES = 1_000;

    /** The blockers a forced entry keeps per source for its log and status; it counts the rest. */
    static final int MAX_FORCED = 1_000;

    /** The cut routes of the sources; a failed stage is an unavailable source. */
    public interface Sources {
        /** Takes a cut of the source's outstanding obligations of the epoch, refused above {@code maxBacklog} unless it is null. */
        CompletionStage<CutTaken> take(ClusterName source, String epoch, Long maxBacklog);

        /** One page of the cut's blockers for the queue incarnation, after the group ID or from the start. */
        CompletionStage<CutPage> page(ClusterName source, String cutId, String incarnation, String after);

        /** Completes or invalidates the cut; a cut no longer open fails the stage. */
        CompletionStage<Void> close(ClusterName source, String cutId, boolean complete);
    }

    /** The controller's view of its queues. */
    public interface Queues {
        /** The current incarnation of the target's queue. */
        String queueId(ClusterName target);

        /** The source's attempts with a failure that it has not acknowledged. */
        int negativePending(ClusterName source);

        /** Whether the target's current queue admitted this attempt of the obligation without a failure. */
        boolean admitted(ClusterName source, String realmId, String epoch, UUID attemptId, String obligationId);
    }

    /** The waits between the walks. */
    @FunctionalInterface
    public interface Delay {
        CompletionStage<Void> after(Duration delay);
    }

    public enum Refusal {
        /** The source holds more outstanding obligations of the epoch than the limit (R-PRX-162). */
        BACKLOG_TOO_LARGE,
        /** The source has not acknowledged a failed attempt (R-DLV-32). */
        NEGATIVE_PENDING,
        /** The source does not record the epoch. */
        EPOCH,
        /** A blocker remained when the deadline passed. */
        BLOCKED,
        /** The blockers did not fit the page limit when the deadline passed. */
        INCOMPLETE,
        /** The source did not answer before the deadline. */
        UNAVAILABLE,
        /** The queue that a cut was checked against was replaced since. */
        REPLACED
    }

    /** A cut held by an entry, checked against the queue incarnation, or {@code null} for the cluster that is not serving. */
    public record Cut(String cutId, String incarnation) {
    }

    /**
     * The blockers that a forced entry passed on a source.
     *
     * @param blockers the first of them, up to {@link #MAX_FORCED}
     * @param omitted  how many more there were, or -1 when the walk did not reach the end
     */
    public record Forced(List<Blocker> blockers, long omitted) {

        public Forced {
            blockers = List.copyOf(blockers);
        }
    }

    /**
     * The result of an entry: entered, with its cuts and what a forced entry passed, or refused.
     *
     * @param source  the source that refused
     * @param count   the backlog or the negative outcomes that refused
     * @param limit   the backlog limit, for {@code BACKLOG_TOO_LARGE}
     * @param blocker the remaining blocker, for {@code BLOCKED}
     * @param reason  why the source did not answer, for {@code UNAVAILABLE}
     */
    public record Entry(Refusal refusal, ClusterName source, Long count, Long limit, Blocker blocker, String reason, Map<ClusterName, Cut> cuts,
            Map<ClusterName, Forced> forced) {

        public Entry {
            cuts = Map.copyOf(cuts);
            forced = Map.copyOf(forced);
        }

        public boolean entered() {
            return refusal == null;
        }

        public static Entry refused(Refusal refusal, ClusterName source, Long count, Long limit, Blocker blocker, String reason) {
            return new Entry(Objects.requireNonNull(refusal), source, count, limit, blocker, reason, Map.of(), Map.of());
        }
    }

    /** What one source ended with; {@code cut} is the cut it holds, also when refused, so that it can be invalidated. */
    private record Side(ClusterName source, Cut cut, Entry refused, Forced forced) {
    }

    private final Sources sources;
    private final Queues queues;
    private final Delay delay;
    private final LongSupplier nanoTime;
    private final long maxBacklog;
    private final Duration budget;
    private final Duration retry;

    /**
     * @param maxBacklog the backlog limit of a source (R-PRX-162)
     * @param budget     the entry deadline (R-PRX-156)
     * @param retry      the pause before walking a blocked cut again
     */
    public SwitchEntry(Sources sources, Queues queues, Delay delay, LongSupplier nanoTime, long maxBacklog, Duration budget, Duration retry) {
        this.sources = sources;
        this.queues = queues;
        this.delay = delay;
        this.nanoTime = nanoTime;
        this.maxBacklog = maxBacklog;
        this.budget = budget;
        this.retry = retry;
    }

    /** The queues of the controller, from its event store and outcome ledger. */
    public static Queues queues(Function<ClusterName, String> queueId, OutcomeLedger ledger) {
        return new Queues() {
            @Override
            public String queueId(ClusterName target) {
                return queueId.apply(target);
            }

            @Override
            public int negativePending(ClusterName source) {
                return ledger.negativePending(source);
            }

            @Override
            public boolean admitted(ClusterName source, String realmId, String epoch, UUID attemptId, String obligationId) {
                return ledger.admitted(new OutcomeLedger.AttemptKey(source, realmId, epoch, attemptId), obligationId);
            }
        };
    }

    /**
     * Enters a switch for the epoch, once the sources acknowledged the handover from the direct route.
     *
     * @param reported   the outstanding obligations that the nodes of each source reported, if known
     * @param notServing the cluster that is not serving, the switch's destination, whose cut its target queue does not clear
     */
    public CompletionStage<Entry> enter(String epoch, Map<ClusterName, Long> reported, ClusterName notServing, boolean force) {
        return enter(epoch, reported, notServing, force, nanoTime.getAsLong() + budget.toNanos());
    }

    /** As above, within the deadline of an entry step that began earlier, by {@link System#nanoTime()}, so the handover and the cuts share one deadline. */
    public CompletionStage<Entry> enter(String epoch, Map<ClusterName, Long> reported, ClusterName notServing, boolean force, long deadline) {
        for (ClusterName source : ClusterName.values()) {
            int negative = queues.negativePending(source);
            if (negative > 0) {
                return CompletableFuture.completedFuture(Entry.refused(Refusal.NEGATIVE_PENDING, source, (long) negative, null, null, null));
            }
        }
        if (!force) {
            for (ClusterName source : ClusterName.values()) {
                Long count = reported.get(source);
                if (count != null && count > maxBacklog) {
                    return CompletableFuture.completedFuture(Entry.refused(Refusal.BACKLOG_TOO_LARGE, source, count, maxBacklog, null, null));
                }
            }
        }
        AtomicBoolean abandoned = new AtomicBoolean();
        Map<ClusterName, CompletableFuture<Side>> sides = new EnumMap<>(ClusterName.class);
        for (ClusterName source : ClusterName.values()) {
            sides.put(source, take(source, epoch, force, source != notServing, deadline, abandoned).toCompletableFuture());
        }
        return CompletableFuture.allOf(sides.values().toArray(CompletableFuture[]::new)).thenCompose(done -> {
            Map<ClusterName, Cut> cuts = new EnumMap<>(ClusterName.class);
            Map<ClusterName, Forced> forced = new EnumMap<>(ClusterName.class);
            Entry refused = null;
            for (ClusterName source : ClusterName.values()) {
                Side side = sides.get(source).join();
                if (side.cut() != null) {
                    cuts.put(source, side.cut());
                }
                if (side.forced() != null) {
                    forced.put(source, side.forced());
                }
                if (refused == null && side.refused() != null) {
                    refused = side.refused();
                }
            }
            if (refused == null) {
                for (ClusterName source : ClusterName.values()) {
                    int negative = queues.negativePending(source);
                    if (negative > 0) {
                        refused = Entry.refused(Refusal.NEGATIVE_PENDING, source, (long) negative, null, null, null);
                        break;
                    }
                }
            }
            if (refused != null) {
                Entry answer = refused;
                return close(cuts, false).thenApply(closed -> answer);
            }
            forced.forEach((source, passed) -> log(source, epoch, passed));
            return CompletableFuture.completedFuture(new Entry(null, null, null, null, null, null, cuts, forced));
        });
    }

    /**
     * Checks an entry again before the switch commits it: a replaced queue or a new negative outcome refuses it and invalidates its cuts, without
     * walking them again (R-PRX-154).
     */
    public CompletionStage<Entry> recheck(Entry entry) {
        Entry checked = recheckNow(entry);
        if (checked == entry) {
            return CompletableFuture.completedFuture(entry);
        }
        return close(entry.cuts(), false).thenApply(closed -> checked);
    }

    /** As {@link #recheck}, without closing the cuts of a refusal, so the switch can decide under its lock and invalidate them afterwards with {@link #close}. */
    public Entry recheckNow(Entry entry) {
        if (!entry.entered()) {
            return entry;
        }
        Entry refused = null;
        for (Map.Entry<ClusterName, Cut> cut : entry.cuts().entrySet()) {
            String incarnation = cut.getValue().incarnation();
            if (incarnation != null && !incarnation.equals(queues.queueId(cut.getKey().peer()))) {
                refused = Entry.refused(Refusal.REPLACED, cut.getKey(), null, null, null, null);
                break;
            }
        }
        for (ClusterName source : ClusterName.values()) {
            int negative = queues.negativePending(source);
            if (refused == null && negative > 0) {
                refused = Entry.refused(Refusal.NEGATIVE_PENDING, source, (long) negative, null, null, null);
            }
        }
        return refused == null ? entry : refused;
    }

    /** Completes the cuts of a committed switch, or invalidates them for an abandoned or replaced one; a failure leaves them to the cleanup. */
    public CompletionStage<Void> close(Entry entry, boolean committed) {
        return close(entry.cuts(), committed);
    }

    private CompletionStage<Void> close(Map<ClusterName, Cut> cuts, boolean complete) {
        List<CompletableFuture<Void>> closes = new ArrayList<>();
        cuts.forEach((source, cut) -> {
            CompletionStage<Void> close;
            try {
                close = sources.close(source, cut.cutId(), complete);
            } catch (RuntimeException e) {
                close = CompletableFuture.failedFuture(e);
            }
            closes.add(close.handle((ok, failure) -> {
                if (failure != null) {
                    LOG.debugf("Cannot %s the entry cut %s of cluster %s: %s", complete ? "complete" : "invalidate", cut.cutId(), source, failure);
                }
                return (Void) null;
            }).toCompletableFuture());
        });
        return CompletableFuture.allOf(closes.toArray(CompletableFuture[]::new));
    }

    private CompletionStage<Side> take(ClusterName source, String epoch, boolean force, boolean pinned, long deadline, AtomicBoolean abandoned) {
        if (abandoned.get()) {
            return CompletableFuture.completedFuture(new Side(source, null, null, null));
        }
        CompletionStage<CutTaken> take;
        try {
            take = bounded(sources.take(source, epoch, force ? null : maxBacklog), deadline);
        } catch (RuntimeException e) {
            take = CompletableFuture.failedFuture(e);
        }
        return take.handle((taken, failure) -> {
            if (failure != null || taken == null) {
                return again(source, null, deadline, abandoned, Entry.refused(Refusal.UNAVAILABLE, source, null, null, null, String.valueOf(failure)),
                        () -> take(source, epoch, force, pinned, deadline, abandoned));
            }
            if (!taken.taken()) {
                Entry refused = taken.refusal() == CutTaken.Refusal.BACKLOG
                        ? Entry.refused(Refusal.BACKLOG_TOO_LARGE, source, taken.members(), maxBacklog, null, null)
                        : Entry.refused(Refusal.EPOCH, source, null, null, null, null);
                abandoned.set(true);
                return CompletableFuture.completedFuture(new Side(source, null, refused, null));
            }
            return walk(source, epoch, taken.cutId(), force, pinned, deadline, abandoned);
        }).thenCompose(stage -> stage);
    }

    /**
     * Walks the cut against the source's pinned queue; the cut of the cluster that is not serving is {@code pinned = false}: read without an
     * incarnation and without matching attempts in flight, so only what its target applied or what was superseded clears it (R-PRX-156).
     */
    private CompletionStage<Side> walk(ClusterName source, String epoch, String cutId, boolean force, boolean pinned, long deadline, AtomicBoolean abandoned) {
        if (abandoned.get()) {
            return CompletableFuture.completedFuture(new Side(source, new Cut(cutId, null), null, null));
        }
        String incarnation = pinned ? queues.queueId(source.peer()) : null;
        Cut cut = new Cut(cutId, incarnation);
        SourceCutCheck.Pages pages = after -> bounded(sources.page(source, cutId, incarnation, after), deadline);
        SourceCutCheck.Admissions admissions = pinned ? queues::admitted : (cluster, realmId, attemptEpoch, attemptId, obligationId) -> false;
        if (force) {
            return forced(source, epoch, cut, pages, admissions, pinned, deadline, abandoned);
        }
        return SourceCutCheck.walk(source, epoch, pages, admissions, MAX_PAGES).thenCompose(result -> switch (result.outcome()) {
            case CLEAR -> CompletableFuture.completedFuture(new Side(source, cut, null, null));
            case INVALID -> take(source, epoch, false, pinned, deadline, abandoned);
            case BLOCKED -> again(source, cut, deadline, abandoned, Entry.refused(Refusal.BLOCKED, source, null, null, result.blocker(), null),
                    () -> walk(source, epoch, cutId, false, pinned, deadline, abandoned));
            case INCOMPLETE -> again(source, cut, deadline, abandoned, Entry.refused(Refusal.INCOMPLETE, source, null, null, null, null),
                    () -> walk(source, epoch, cutId, false, pinned, deadline, abandoned));
            case UNAVAILABLE -> again(source, cut, deadline, abandoned, Entry.refused(Refusal.UNAVAILABLE, source, null, null, null, result.reason()),
                    () -> walk(source, epoch, cutId, false, pinned, deadline, abandoned));
        });
    }

    /** Walks the whole cut once and keeps its blockers instead of waiting for them; an invalid cut is taken again and a failed read retried. */
    private CompletionStage<Side> forced(ClusterName source, String epoch, Cut cut, SourceCutCheck.Pages pages, SourceCutCheck.Admissions admissions,
            boolean pinned, long deadline, AtomicBoolean abandoned) {
        List<Blocker> kept = new ArrayList<>();
        long[] omitted = {0};
        return collect(source, epoch, pages, admissions, null, MAX_PAGES, kept, omitted).thenCompose(outcome -> switch (outcome) {
            case CLEAR -> CompletableFuture.completedFuture(new Side(source, cut, null, new Forced(kept, omitted[0])));
            case INCOMPLETE -> CompletableFuture.completedFuture(new Side(source, cut, null, new Forced(kept, -1)));
            case INVALID -> take(source, epoch, true, pinned, deadline, abandoned);
            default -> again(source, cut, deadline, abandoned, Entry.refused(Refusal.UNAVAILABLE, source, null, null, null, "the cut cannot be read"),
                    () -> walk(source, epoch, cut.cutId(), true, pinned, deadline, abandoned));
        });
    }

    private static CompletionStage<SourceCutCheck.Outcome> collect(ClusterName source, String epoch, SourceCutCheck.Pages pages,
            SourceCutCheck.Admissions admissions, String after, int left, List<Blocker> kept, long[] omitted) {
        if (left == 0) {
            return CompletableFuture.completedFuture(SourceCutCheck.Outcome.INCOMPLETE);
        }
        CompletionStage<CutPage> read;
        try {
            read = pages.after(after);
        } catch (RuntimeException e) {
            return CompletableFuture.completedFuture(SourceCutCheck.Outcome.UNAVAILABLE);
        }
        return read.handle((page, failure) -> {
            if (failure != null || page == null) {
                return CompletableFuture.completedFuture(SourceCutCheck.Outcome.UNAVAILABLE);
            }
            if (!page.open()) {
                return CompletableFuture.completedFuture(SourceCutCheck.Outcome.INVALID);
            }
            for (Blocker blocker : page.blockers()) {
                if (!SourceCutCheck.admitted(source, epoch, blocker, admissions)) {
                    if (kept.size() < MAX_FORCED) {
                        kept.add(blocker);
                    } else {
                        omitted[0]++;
                    }
                }
            }
            if (page.next() == null) {
                return CompletableFuture.completedFuture(SourceCutCheck.Outcome.CLEAR);
            }
            return collect(source, epoch, pages, admissions, page.next(), left - 1, kept, omitted);
        }).thenCompose(stage -> stage);
    }

    /**
     * Runs {@code next} after the pause unless the deadline passed, also during the pause, or the other source refused; then the source ends with
     * {@code refused}, so a call that the deadline would cut short does not replace what held the entry with a timeout.
     */
    private CompletionStage<Side> again(ClusterName source, Cut cut, long deadline, AtomicBoolean abandoned, Entry refused,
            Supplier<CompletionStage<Side>> next) {
        if (abandoned.get()) {
            return CompletableFuture.completedFuture(new Side(source, cut, null, null));
        }
        long left = deadline - nanoTime.getAsLong();
        if (left <= 0) {
            abandoned.set(true);
            return CompletableFuture.completedFuture(new Side(source, cut, refused, null));
        }
        return delay.after(Duration.ofNanos(Math.min(left, retry.toNanos()))).thenCompose(waited -> {
            if (deadline - nanoTime.getAsLong() <= 0) {
                abandoned.set(true);
                return CompletableFuture.completedFuture(new Side(source, cut, refused, null));
            }
            return next.get();
        });
    }

    /** The source's answer, failed once the deadline passes; a cut that the source takes after that is left to the cleanup. */
    private <T> CompletionStage<T> bounded(CompletionStage<T> call, long deadline) {
        long left = Math.max(1, deadline - nanoTime.getAsLong());
        return call.toCompletableFuture().copy().orTimeout(left, TimeUnit.NANOSECONDS);
    }

    private static void log(ClusterName source, String epoch, Forced forced) {
        if (forced.blockers().isEmpty() && forced.omitted() == 0) {
            return;
        }
        Map<String, List<Blocker>> byRealm = forced.blockers().stream().collect(Collectors.groupingBy(Blocker::realmId));
        byRealm.forEach((realm, blockers) -> LOG.warnf(
                "A forced switch did not wait for %d outbox entries of cluster %s, realm %s, epoch %s, which its outbox delivers later: %s",
                blockers.size(), source, LogValues.quote(realm, 64), LogValues.quote(epoch, 64),
                blockers.stream().map(Blocker::obligationId).collect(Collectors.joining(", "))));
        if (forced.omitted() != 0) {
            LOG.warnf("A forced switch did not wait for %s more outbox entries of cluster %s, epoch %s, which it does not list",
                    forced.omitted() < 0 ? "an unknown number of" : String.valueOf(forced.omitted()), source, LogValues.quote(epoch, 64));
        }
    }
}
