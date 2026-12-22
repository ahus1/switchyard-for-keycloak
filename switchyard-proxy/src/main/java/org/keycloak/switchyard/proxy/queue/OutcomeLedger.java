// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.ObligationOutcomes.Failure;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore.ParkedKey;

/**
 * What became of each protected item of an original batch, by the batch's dispatch attempt, through the queue's transformations (R-DLV-30, R-PRX-84, D-361).
 * An attempt is tracked by its unresolved obligation IDs, not by a {@code seqId}: delivery resolves an item as applied, a logout or deletion that suppresses
 * it as superseded, a failed or expired delivery as failed; a parked item stays unresolved with its key until the separate delivery of the key's resync
 * settles.
 * Echoes and resyncs carry no attempt, so they never count as the original.
 * Purge abandons the attempts of the purged queue without an outcome, as purge is not supersession and the source sends the work again.
 * An attempt settles once no item is unresolved, confirmed or with its failed items, and waits in {@link #drain()} for the callback, which settles the
 * source's groups of the attempt (D-376); nothing here calls out, so the store may call it under its lock.
 */
public final class OutcomeLedger {

    /** What became of one item. */
    public enum Disposition {
        APPLIED,
        SUPERSEDED,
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
     */
    public record AttemptOutcome(AttemptKey attempt, List<Failure> failures) {

        /** Whether the attempt is confirmed as a whole. */
        public boolean confirmed() {
            return failures.isEmpty();
        }
    }

    private static final class Tracked {
        final Set<String> unresolved = new LinkedHashSet<>();
        final Map<String, Failure> failures = new LinkedHashMap<>();
    }

    private final Map<AttemptKey, Tracked> attempts = new HashMap<>();
    /** The obligations of parked items by their cluster and key, until a resync request asks for the key. */
    private final Map<ClusterName, Map<ParkedKey, List<Ref>>> parked = new EnumMap<>(ClusterName.class);
    /** The obligations of the keys a resync request asks for, until a resync batch of the cluster carries them. */
    private final Map<ClusterName, Map<ParkedKey, List<Ref>>> expected = new EnumMap<>(ClusterName.class);
    /** The obligations a queued resync batch carries, by its {@code seqId} and key, until its delivery settles. */
    private final Map<Long, Map<ParkedKey, List<Ref>>> linked = new HashMap<>();
    private final List<AttemptOutcome> outcomes = new ArrayList<>();

    public OutcomeLedger() {
        for (ClusterName cluster : ClusterName.values()) {
            parked.put(cluster, new LinkedHashMap<>());
            expected.put(cluster, new LinkedHashMap<>());
        }
    }

    /** The protected obligations of the items, which only an original attempt carries; empty for echoes, resyncs and unprotected work. */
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

    /**
     * The key a resync is matched by: a session by its ID, as a resync may not know its user, otherwise the user.
     */
    public static ParkedKey normalized(ParkedKey key) {
        return key.sessionId() != null ? new ParkedKey(key.realm(), null, key.sessionId()) : new ParkedKey(key.realm(), key.userId(), null);
    }

    /** The queue accepted the batch: its protected items are unresolved until their outcome is known. */
    public synchronized void accepted(SwitchyardBatch batch) {
        for (Ref ref : refs(batch, batch.items())) {
            attempts.computeIfAbsent(ref.attempt(), k -> new Tracked()).unresolved.add(ref.obligationId());
        }
    }

    /** Resolves the obligations as applied or superseded; an obligation of an abandoned or settled attempt is ignored. */
    public synchronized void resolve(Collection<Ref> refs, Disposition disposition) {
        if (disposition == Disposition.FAILED) {
            throw new IllegalArgumentException("a failure needs its reason");
        }
        settle(refs, null);
    }

    /**
     * Resolves the obligations as failed for the reason, a short code such as {@code expired}; the source sends their groups again only once T-424 decides
     * which failures a retry can pass.
     */
    public synchronized void fail(Collection<Ref> refs, String reason) {
        settle(refs, Objects.requireNonNull(reason));
    }

    private void settle(Collection<Ref> refs, String reason) {
        Set<AttemptKey> touched = new LinkedHashSet<>();
        for (Ref ref : refs) {
            Tracked tracked = attempts.get(ref.attempt());
            if (tracked != null && tracked.unresolved.remove(ref.obligationId())) {
                if (reason != null) {
                    tracked.failures.put(ref.obligationId(), new Failure(ref.obligationId(), ref.groupId(), false, reason));
                }
                touched.add(ref.attempt());
            }
        }
        for (AttemptKey key : touched) {
            Tracked tracked = attempts.get(key);
            if (tracked.unresolved.isEmpty()) {
                attempts.remove(key);
                outcomes.add(new AttemptOutcome(key, List.copyOf(tracked.failures.values())));
            }
        }
    }

    /** A parked item's obligations stay unresolved with its key until the key's resync settles (R-DLV-30). */
    public synchronized void park(ClusterName cluster, ParkedKey key, Collection<Ref> refs) {
        if (!refs.isEmpty()) {
            parked.get(cluster).computeIfAbsent(normalized(key), k -> new ArrayList<>()).addAll(refs);
        }
    }

    /** A resync request asks the cluster for the keys: their parked obligations wait for the resync batch that carries them. */
    public synchronized void expect(ClusterName cluster, Collection<ParkedKey> keys) {
        for (ParkedKey key : keys) {
            ParkedKey normalized = normalized(key);
            List<Ref> refs = parked.get(cluster).remove(normalized);
            if (refs != null) {
                expected.get(cluster).computeIfAbsent(normalized, k -> new ArrayList<>()).addAll(refs);
            }
        }
    }

    /** Takes the expected obligations of the key, which a resync batch of the cluster now carries. */
    public synchronized List<Ref> takeExpected(ClusterName cluster, ParkedKey key) {
        List<Ref> refs = expected.get(cluster).remove(normalized(key));
        return refs == null ? List.of() : refs;
    }

    /** The resync batch queued as {@code seqId} carries the obligations of the key until its delivery settles. */
    public synchronized void link(long seqId, ParkedKey key, Collection<Ref> refs) {
        if (!refs.isEmpty()) {
            linked.computeIfAbsent(seqId, k -> new LinkedHashMap<>()).computeIfAbsent(normalized(key), k -> new ArrayList<>()).addAll(refs);
        }
    }

    /** A logout or deletion suppressed the key's item of the queued resync batch. */
    public synchronized void supersedeLinked(long seqId, ParkedKey key) {
        Map<ParkedKey, List<Ref>> keys = linked.get(seqId);
        List<Ref> refs = keys == null ? null : keys.remove(normalized(key));
        if (refs != null) {
            settle(refs, null);
        }
        if (keys != null && keys.isEmpty()) {
            linked.remove(seqId);
        }
    }

    /** The delivery of the queued batch ended: the parked obligations it carried take its outcome, failed for the reason unless it is null. */
    public synchronized void ended(long seqId, String reason) {
        Map<ParkedKey, List<Ref>> keys = linked.remove(seqId);
        if (keys != null) {
            settle(keys.values().stream().flatMap(List::stream).toList(), reason);
        }
    }

    /**
     * The resync request for the keys ended: an obligation that no resync batch took is failed, as the source sent no current state for it, or the request
     * was given up (R-RSY-9, R-SPI-113).
     */
    public synchronized void answered(ClusterName cluster, Collection<ParkedKey> keys) {
        List<Ref> failed = new ArrayList<>();
        for (ParkedKey key : keys) {
            List<Ref> refs = expected.get(cluster).remove(normalized(key));
            if (refs != null) {
                failed.addAll(refs);
            }
        }
        settle(failed, "no resync");
    }

    /** The parked key was lost before a resync could ask for it. */
    public synchronized void lostKey(ClusterName cluster, ParkedKey key) {
        List<Ref> refs = parked.get(cluster).remove(normalized(key));
        if (refs != null) {
            settle(refs, "parked key lost");
        }
    }

    /** The cluster's parked keys were lost or purged: the obligations still waiting for their resync request fail. */
    public synchronized void lostKeys(ClusterName cluster) {
        List<Ref> refs = new ArrayList<>();
        parked.get(cluster).values().forEach(refs::addAll);
        expected.get(cluster).values().forEach(refs::addAll);
        parked.get(cluster).clear();
        expected.get(cluster).clear();
        settle(refs, "parked key lost");
    }

    /** The target's queue was purged: its attempts are forgotten without an outcome, as purge is not supersession (R-DLV-30). */
    public synchronized void abandon(ClusterName target) {
        ClusterName source = target.peer();
        attempts.keySet().removeIf(key -> key.source() == source);
        Predicate<Ref> abandoned = ref -> ref.attempt().source() == source;
        for (ClusterName cluster : ClusterName.values()) {
            removeRefs(parked.get(cluster), abandoned);
            removeRefs(expected.get(cluster), abandoned);
        }
        for (Iterator<Map<ParkedKey, List<Ref>>> it = linked.values().iterator(); it.hasNext();) {
            Map<ParkedKey, List<Ref>> keys = it.next();
            removeRefs(keys, abandoned);
            if (keys.isEmpty()) {
                it.remove();
            }
        }
    }

    private static void removeRefs(Map<ParkedKey, List<Ref>> keys, Predicate<Ref> which) {
        keys.values().forEach(refs -> refs.removeIf(which));
        keys.values().removeIf(List::isEmpty);
    }

    /** The obligations of the attempt still unresolved; empty once it settled or when it is not tracked. */
    public synchronized Set<String> unresolved(AttemptKey attempt) {
        Tracked tracked = attempts.get(attempt);
        return tracked == null ? Set.of() : Set.copyOf(tracked.unresolved);
    }

    /** Takes the outcomes waiting for their callbacks, in the order they arose. */
    public synchronized List<AttemptOutcome> drain() {
        List<AttemptOutcome> drained = List.copyOf(outcomes);
        outcomes.clear();
        return drained;
    }
}
