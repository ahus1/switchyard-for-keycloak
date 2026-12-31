// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Predicate;

import org.keycloak.switchyard.common.ApplyAnswer;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CrossingChange;
import org.keycloak.switchyard.common.MissingReference;
import org.keycloak.switchyard.common.ObligationOutcomes.Failure;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;

/**
 * What became of each protected item of an original batch, by the batch's dispatch attempt, through the queue's transformations (R-DLV-30, D-361).
 * An attempt is tracked by its unresolved obligation IDs, not by a {@code seqId}: delivery resolves an item as applied, a failed or expired delivery as failed.
 * Resyncs carry no attempt, so they never count as the original.
 * Purge abandons the attempts of the purged queue without an outcome, and the source sends the work again.
 * An attempt settles once no item is unresolved, confirmed or with its failed items, and waits for the callback, which settles the source's groups of the
 * attempt (D-376).
 * <p>
 * The outcomes the source has not yet acknowledged are bounded by a window of {@link #CAPACITY} slots per source (R-DLV-31): an attempt takes a slot when
 * its delivery starts, and frees it once the source acknowledged its callback; with no slot free, delivery of that
 * direction's attempts pauses. An attempt that settles without a slot waits for one in a list the store counts against the queue's bytes; a spill write failure's outcome is held in a reserve outside the window,
 * which the store bounds by its writer's hand-offs.
 * Nothing here calls out except the listeners, which must not block, so the store may call it under its lock.
 */
public final class OutcomeLedger {

    /** The slots per source: the attempts whose delivery started and whose callback the source has not acknowledged. */
    public static final int CAPACITY = 10_000;

    /** What became of one item. */
    public enum Disposition {
        APPLIED,
        FAILED
    }

    /** One dispatch attempt of the source, for one realm. */
    public record AttemptKey(ClusterName source, String realm, String recordingEpoch, UUID attemptId) {
    }

    /** One protected obligation of an attempt, with the group that recorded it. */
    public record Ref(AttemptKey attempt, UUID groupId, String obligationId) {
    }

    /**
     * What the callback reports for a settled attempt (R-SPI-113).
     *
     * @param failures the items that did not apply, empty when the attempt is confirmed
     * @param listed the target's lists per applied item, which a confirmation carries to the source (R-APL-43)
     */
    public record AttemptOutcome(AttemptKey attempt, List<Failure> failures, List<ApplyAnswer.Listing> listed) {

        public AttemptOutcome(AttemptKey attempt, List<Failure> failures) {
            this(attempt, failures, List.of());
        }

        /** Whether the attempt is confirmed as a whole. */
        public boolean confirmed() {
            return failures.isEmpty();
        }
    }

    private static final class Tracked {
        final Set<String> unresolved = new LinkedHashSet<>();
        final Map<String, Failure> failures = new LinkedHashMap<>();
        final List<ApplyAnswer.Listing> listed = new ArrayList<>();
        boolean spillFailed;
    }

    private final int capacity;
    private final Map<AttemptKey, Tracked> attempts = new HashMap<>();
    /** The attempts holding a slot, by source: tracked, settled or with their callback on its way. */
    private final Map<ClusterName, Set<AttemptKey>> slots = new EnumMap<>(ClusterName.class);
    /** The settled outcomes with a slot or in the reserve that wait for their callback, the oldest first. */
    private final Map<AttemptKey, AttemptOutcome> waiting = new LinkedHashMap<>();
    /** The outcomes whose callback is on its way. */
    private final Map<AttemptKey, AttemptOutcome> sending = new HashMap<>();
    /** The outcomes that settled without a slot, by source, the oldest first, until one is free. */
    private final Map<ClusterName, LinkedHashMap<AttemptKey, AttemptOutcome>> unslotted = new EnumMap<>(ClusterName.class);
    /** The outcomes of spill write failures, outside the window. */
    private final Set<AttemptKey> reserve = new HashSet<>();
    private final List<Consumer<ClusterName>> outcomeListeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<ClusterName>> slotListeners = new CopyOnWriteArrayList<>();
    public OutcomeLedger() {
        this(CAPACITY);
    }

    OutcomeLedger(int capacity) {
        this.capacity = capacity;
        for (ClusterName cluster : ClusterName.values()) {
            slots.put(cluster, new HashSet<>());
            unslotted.put(cluster, new LinkedHashMap<>());
        }
    }

    /** Calls the listener with the source whenever an outcome waits for its callback; it runs under the store's lock and must not block. */
    public void onOutcome(Consumer<ClusterName> listener) {
        outcomeListeners.add(listener);
    }

    /** Calls the listener with the target whose attempts may claim slots again; it runs under the store's lock and must not block. */
    public void onSlotFreed(Consumer<ClusterName> listener) {
        slotListeners.add(listener);
    }

    private static AttemptKey key(SwitchyardBatch batch) {
        return batch.attemptId() == null ? null : new AttemptKey(batch.sourceCluster(), batch.realm(), batch.recordingEpoch(), batch.attemptId());
    }

    /**
     * Whether the batch's delivery may start: it takes its attempt's slot unless it holds one, or its attempt has nothing unresolved; false leaves the
     * batch queued until a slot frees (R-DLV-31).
     */
    public synchronized boolean holdSlot(SwitchyardBatch batch) {
        AttemptKey key = key(batch);
        if (key == null || !attempts.containsKey(key)) {
            return true;
        }
        Set<AttemptKey> held = slots.get(key.source());
        if (held.contains(key)) {
            return true;
        }
        if (held.size() >= capacity) {
            return false;
        }
        held.add(key);
        return true;
    }

    /** Whether the batch's attempt holds a slot, so the source learns of it only by its callback. */
    public synchronized boolean holdsSlot(SwitchyardBatch batch) {
        AttemptKey key = key(batch);
        return key != null && slots.get(key.source()).contains(key);
    }

    /** The protected obligations of the items, which only an original attempt carries; empty for resyncs and unprotected work. */
    public static List<Ref> refs(SwitchyardBatch batch, Collection<SwitchyardItem> items) {
        if (batch.attemptId() == null) {
            return List.of();
        }
        List<Ref> refs = new ArrayList<>();
        for (SwitchyardItem item : items) {
            if (item.obligationId() != null && item.groupId() != null) {
                refs.add(new Ref(new AttemptKey(batch.sourceCluster(), batch.realm(), batch.recordingEpoch(), batch.attemptId()), item.groupId(),
                        item.obligationId()));
            }
        }
        return refs;
    }

    /** The queue accepted the batch: its protected items are unresolved until their outcome is known. */
    public synchronized void accepted(SwitchyardBatch batch) {
        for (Ref ref : refs(batch, batch.items())) {
            attempts.computeIfAbsent(ref.attempt(), k -> new Tracked()).unresolved.add(ref.obligationId());
        }
    }

    /** Resolves the obligations as applied; an obligation of an abandoned or settled attempt is ignored. */
    public synchronized void resolve(Collection<Ref> refs, Disposition disposition) {
        if (disposition == Disposition.FAILED) {
            throw new IllegalArgumentException("a failure needs its reason");
        }
        settle(refs, null, false);
    }

    /** Resolves the obligations as applied, with the target's lists of its answer for the confirmation (R-APL-43). */
    public synchronized void applied(Collection<Ref> refs, List<ApplyAnswer.Listing> listed) {
        for (Ref ref : refs) {
            Tracked tracked = attempts.get(ref.attempt());
            if (tracked != null && tracked.unresolved.contains(ref.obligationId())) {
                tracked.listed.addAll(listed.stream().filter(l -> ref.obligationId().equals(l.obligationId())).toList());
            }
        }
        settle(refs, null, false);
    }

    /**
     * The target returned the batch with {@code CROSSING_CHANGE}: its obligations fail with the refusal's names, and the source decides per group
     * whether to send again, settle or park (R-DLV-34, R-SPI-122).
     */
    public synchronized void returned(Collection<Ref> refs, List<CrossingChange> changes) {
        Map<String, CrossingChange> named = new HashMap<>();
        for (CrossingChange change : changes) {
            if (change != null && change.refusedObligationId() != null) {
                named.put(change.refusedObligationId(), change);
            }
        }
        settle(refs, CrossingChange.Refusal.ERROR, true, named, Map.of());
    }

    /**
     * The target returned the batch with {@code missing_reference}: its obligations fail so the source sends the groups again, and the one whose item
     * names the object carries it (R-DLV-35).
     */
    public synchronized void returned(Collection<Ref> refs, Map<String, MissingReference> missing) {
        settle(refs, MissingReference.Refusal.ERROR, true, Map.of(), missing);
    }

    /** Resolves the obligations as failed for good for the reason, a short code such as {@code expired}: the source makes their groups dead letters (R-SPI-113). */
    public synchronized void fail(Collection<Ref> refs, String reason) {
        settle(refs, Objects.requireNonNull(reason), false);
    }

    /**
     * Resolves the obligations as failed for a reason of the controller's own, such as a failed write: the source sends their groups again, as nothing in the
     * changes stops them from applying (R-SPI-113).
     */
    public synchronized void failRetryable(Collection<Ref> refs, String reason) {
        settle(refs, Objects.requireNonNull(reason), true);
    }

    /**
     * The spill write of the batch failed: its obligations fail, and an attempt that holds no slot keeps its outcome in the reserve outside the window, so a
     * failing disk does not wait for slots (R-PRX-79).
     */
    public synchronized void spillWriteFailed(Collection<Ref> refs) {
        for (Ref ref : refs) {
            Tracked tracked = attempts.get(ref.attempt());
            if (tracked != null) {
                tracked.spillFailed = true;
            }
        }
        settle(refs, "spill write failed", true);
    }

    private void settle(Collection<Ref> refs, String reason, boolean retry) {
        settle(refs, reason, retry, Map.of(), Map.of());
    }

    private void settle(Collection<Ref> refs, String reason, boolean retry, Map<String, CrossingChange> crossing, Map<String, MissingReference> missing) {
        Set<AttemptKey> touched = new LinkedHashSet<>();
        for (Ref ref : refs) {
            Tracked tracked = attempts.get(ref.attempt());
            if (tracked != null && tracked.unresolved.remove(ref.obligationId())) {
                if (reason != null) {
                    tracked.failures.put(ref.obligationId(), new Failure(ref.obligationId(), ref.groupId(), retry, reason, crossing.get(ref.obligationId()), missing.get(ref.obligationId())));
                }
                touched.add(ref.attempt());
            }
        }
        for (AttemptKey key : touched) {
            Tracked tracked = attempts.get(key);
            if (tracked.unresolved.isEmpty()) {
                attempts.remove(key);
                settled(new AttemptOutcome(key, List.copyOf(tracked.failures.values()), tracked.failures.isEmpty() ? List.copyOf(tracked.listed) : List.of()),
                        tracked.spillFailed);
            }
        }
    }

    private void settled(AttemptOutcome outcome, boolean spillFailed) {
        AttemptKey key = outcome.attempt();
        Set<AttemptKey> held = slots.get(key.source());
        if (held.contains(key)) {
            waits(outcome);
        } else if (spillFailed && !outcome.confirmed()) {
            reserve.add(key);
            waits(outcome);
        } else if (held.size() < capacity) {
            held.add(key);
            waits(outcome);
        } else {
            unslotted.get(key.source()).put(key, outcome);
        }
    }

    private void waits(AttemptOutcome outcome) {
        waiting.put(outcome.attempt(), outcome);
        outcomeListeners.forEach(listener -> listener.accept(outcome.attempt().source()));
    }

    /** Frees the attempt's slot, or its place in the reserve; outcomes waiting for a slot take the freed ones. */
    private void free(AttemptKey key) {
        if (reserve.remove(key)) {
            return;
        }
        if (slots.get(key.source()).remove(key)) {
            promote(key.source());
            slotListeners.forEach(listener -> listener.accept(key.source().peer()));
        }
    }

    private void promote(ClusterName source) {
        Set<AttemptKey> held = slots.get(source);
        Iterator<AttemptOutcome> it = unslotted.get(source).values().iterator();
        while (held.size() < capacity && it.hasNext()) {
            AttemptOutcome outcome = it.next();
            it.remove();
            held.add(outcome.attempt());
            waits(outcome);
        }
    }

    /** The target's queue was purged: its attempts are forgotten without an outcome, as purge is not supersession (R-DLV-30). */
    public synchronized void abandon(ClusterName target) {
        forget(key -> key.source() == target.peer());
    }

    /**
     * The established recording epoch changed: the attempts of every other epoch are forgotten without an outcome, as their sources cleared these obligations
     * when the epoch ended (R-DLV-33, R-TST-35).
     */
    public synchronized void endEpochs(String established) {
        forget(key -> !Objects.equals(key.recordingEpoch(), established));
    }

    private void forget(Predicate<AttemptKey> which) {
        for (ClusterName source : ClusterName.values()) {
            List<AttemptKey> dropped = attempts.keySet().stream().filter(key -> key.source() == source && which.test(key)).toList();
            dropped.forEach(attempts::remove);
            // settled outcomes stay: the source learns of them, and their slots free once it acknowledged them
            boolean freed = slots.get(source).removeAll(dropped);
            if (freed) {
                promote(source);
                ClusterName target = source.peer();
                slotListeners.forEach(listener -> listener.accept(target));
            }
        }
    }

    /**
     * Whether the queue accepted this attempt of the obligation and holds no failure for it: the attempt is tracked, or settled and waiting for its
     * callback, and the obligation did not fail. A purge abandons the target's attempts, so only the current incarnation admits (R-PRX-156, R-DLV-32).
     */
    public synchronized boolean admitted(AttemptKey attempt, String obligationId) {
        Tracked tracked = attempts.get(attempt);
        if (tracked != null) {
            return !tracked.failures.containsKey(obligationId);
        }
        AttemptOutcome outcome = waiting.get(attempt);
        if (outcome == null) {
            outcome = sending.get(attempt);
        }
        if (outcome == null) {
            outcome = unslotted.get(attempt.source()).get(attempt);
        }
        return outcome != null && outcome.failures().stream().noneMatch(failure -> failure.obligationId().equals(obligationId));
    }

    /** The obligations of the attempt still unresolved; empty once it settled or when it is not tracked. */
    public synchronized Set<String> unresolved(AttemptKey attempt) {
        Tracked tracked = attempts.get(attempt);
        return tracked == null ? Set.of() : Set.copyOf(tracked.unresolved);
    }

    /**
     * Takes up to {@code max} outcomes of the source for one callback, all of one realm and recording epoch, the oldest first; they are on their way until
     * {@link #acknowledged} or {@link #unsent}.
     */
    public synchronized List<AttemptOutcome> take(ClusterName source, int max) {
        List<AttemptOutcome> taken = new ArrayList<>();
        AttemptKey first = null;
        for (Iterator<AttemptOutcome> it = waiting.values().iterator(); it.hasNext() && taken.size() < max;) {
            AttemptOutcome outcome = it.next();
            AttemptKey key = outcome.attempt();
            if (key.source() != source || first != null && !(key.realm().equals(first.realm()) && Objects.equals(key.recordingEpoch(), first.recordingEpoch()))) {
                continue;
            }
            first = first == null ? key : first;
            it.remove();
            sending.put(key, outcome);
            taken.add(outcome);
        }
        return taken;
    }

    /** The source stored the outcomes, or refused them for good: their slots free. */
    public synchronized void acknowledged(Collection<AttemptKey> keys) {
        for (AttemptKey key : keys) {
            if (sending.remove(key) != null) {
                free(key);
            }
        }
    }

    /** The callback with the outcomes did not reach the source: they wait again, ahead of the newer ones. */
    public synchronized void unsent(Collection<AttemptKey> keys) {
        Map<AttemptKey, AttemptOutcome> again = new LinkedHashMap<>();
        for (AttemptKey key : keys) {
            AttemptOutcome outcome = sending.remove(key);
            if (outcome != null) {
                again.put(key, outcome);
            }
        }
        if (!again.isEmpty()) {
            again.putAll(waiting);
            waiting.clear();
            waiting.putAll(again);
            outcomeListeners.forEach(listener -> listener.accept(keys.iterator().next().source()));
        }
    }

    /**
     * The source learned the batch's outcome from the answer to its dispatch, as applied or failed: a settled outcome that still waits needs no callback,
     * and its slot frees; one on its way is left to its callback.
     */
    public synchronized void answeredDirectly(SwitchyardBatch batch) {
        AttemptKey key = key(batch);
        if (key == null || attempts.containsKey(key)) {
            return;
        }
        if (waiting.remove(key) != null) {
            free(key);
        } else {
            unslotted.get(key.source()).remove(key);
        }
    }

    /**
     * Whether nothing of the source is left: no attempt still tracked, no outcome waiting for or on its callback, in the window, in the reserve or
     * without a slot (R-ING-11).
     */
    public synchronized boolean idle(ClusterName source) {
        Predicate<AttemptKey> own = key -> key.source() == source;
        return slots.get(source).isEmpty() && unslotted.get(source).isEmpty() && attempts.keySet().stream().noneMatch(own)
                && waiting.keySet().stream().noneMatch(own) && sending.keySet().stream().noneMatch(own) && reserve.stream().noneMatch(own);
    }

    /** The source's slots in use, for the status and tests. */
    public synchronized int slotsHeld(ClusterName source) {
        return slots.get(source).size();
    }

    /** The source's outcomes that settled without a slot and wait for one; the store counts them against the queue's bytes. */
    public synchronized int unslotted(ClusterName source) {
        return unslotted.get(source).size();
    }

    /** The source's spill write failures whose callback the source has not acknowledged. */
    public synchronized int spillFailuresHeld(ClusterName source) {
        return (int) reserve.stream().filter(key -> key.source() == source).count();
    }

    /**
     * The source's attempts with a failed item that the source has not acknowledged: a switch must not trust the source's view of its work while any is
     * pending (R-DLV-32).
     */
    public synchronized int negativePending(ClusterName source) {
        Predicate<AttemptOutcome> negative = outcome -> outcome.attempt().source() == source && !outcome.confirmed();
        long count = attempts.entrySet().stream().filter(e -> e.getKey().source() == source && !e.getValue().failures.isEmpty()).count();
        count += waiting.values().stream().filter(negative).count();
        count += sending.values().stream().filter(negative).count();
        count += unslotted.get(source).values().stream().filter(negative).count();
        return (int) count;
    }

    /** Takes all outcomes waiting for their callbacks, the oldest first, and acknowledges them at once, as tests do in place of the callbacks. */
    synchronized List<AttemptOutcome> drain() {
        List<AttemptOutcome> drained = new ArrayList<>();
        for (ClusterName source : ClusterName.values()) {
            List<AttemptOutcome> taken;
            while (!(taken = take(source, Integer.MAX_VALUE)).isEmpty()) {
                drained.addAll(taken);
            }
        }
        acknowledged(drained.stream().map(AttemptOutcome::attempt).toList());
        return drained;
    }
}
