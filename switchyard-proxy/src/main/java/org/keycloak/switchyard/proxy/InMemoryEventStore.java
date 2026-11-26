// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import io.opentelemetry.context.Context;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.stream.Collectors;
import org.keycloak.switchyard.common.BatchSummary;
import org.keycloak.switchyard.common.ClearFields;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.FederatedUserUpsert;
import org.keycloak.switchyard.common.GrantRevoke;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserLogout;
import org.keycloak.switchyard.common.UserSessions;
import org.keycloak.switchyard.common.UserUpsert;

/**
 * Single-instance {@link SwitchyardEventStore} with per-user and per-session scheduling (D-8, D-25).
 * All state changes happen under one lock, so scheduling decisions are consistent; the work under it is linear in the queue length.
 */
public final class InMemoryEventStore implements SwitchyardEventStore {

    private static final class Entry {
        final long seqId;
        SwitchyardBatch batch;
        final long size;
        final Set<String> keys;
        final Set<String> holdKeys;
        boolean claimed;
        final Context context;
        Instant notBefore = Instant.MIN;
        final Instant acceptedAt;
        Instant countedUntil;
        Duration failedFor = Duration.ZERO;
        boolean fresh;
        boolean draining;

        Entry(long seqId, SwitchyardBatch batch, long size, Set<String> keys, Context context, Instant acceptedAt) {
            this.acceptedAt = acceptedAt;
            this.context = context;
            this.seqId = seqId;
            this.batch = batch;
            this.size = size;
            this.keys = keys;
            this.holdKeys = holdKeys(batch, keys);
        }

        boolean holds(Set<String> others) {
            return holdKeys.stream().anyMatch(others::contains);
        }

        boolean sharesKey(Set<String> others) {
            return keys.stream().anyMatch(others::contains);
        }

        QueuedBatch view() {
            return new QueuedBatch(seqId, batch, context, acceptedAt, fresh, draining);
        }
    }

    private static final class Queue {
        final ConcurrentSkipListMap<Long, Entry> open = new ConcurrentSkipListMap<>();
        final ConcurrentSkipListMap<Long, FailedBatch> failed = new ConcurrentSkipListMap<>();
        long delivered;
        long openBytes;
        long rejected;
        long droppedItems;
        long echoedLogouts;
        String lastError;
        Instant lastCheck;
        boolean lastReady;
    }

    private final Object lock = new Object();
    private final Sequencer sequencer;
    private final Clock clock;
    private final Map<ClusterName, Queue> queues = new EnumMap<>(ClusterName.class);

    public InMemoryEventStore(Sequencer sequencer, Clock clock) {
        this.sequencer = Objects.requireNonNull(sequencer);
        this.clock = Objects.requireNonNull(clock);
        for (ClusterName name : ClusterName.values()) {
            queues.put(name, new Queue());
        }
    }

    @Override
    public OptionalLong store(SwitchyardBatch batch, long size, long maxBytes, boolean draining, Context context) {
        Objects.requireNonNull(batch);
        synchronized (lock) {
            Queue queue = queues.get(batch.sourceCluster().peer());
            if (queue.openBytes >= maxBytes) {
                queue.rejected++;
                return OptionalLong.empty();
            }
            Queue origin = queues.get(batch.sourceCluster());
            List<SwitchyardItem> logouts = batch.items().stream().filter(InMemoryEventStore::supersedes).toList();
            if (!logouts.isEmpty()) {
                supersede(origin, logouts);
            }
            SwitchyardBatch stored = dropSuperseded(origin, queue, batch);
            long seqId = sequencer.next();
            Entry entry = new Entry(seqId, stored, size, keys(batch), context, clock.instant());
            entry.fresh = !anyWaiting(queue);
            entry.draining = draining;
            queue.open.put(seqId, entry);
            queue.openBytes += size;
            if (draining) {
                echo(origin, batch);
            }
            return OptionalLong.of(seqId);
        }
    }

    /**
     * Whether a batch of the queue waits for delivery: it is open, not claimed, and does not share a key with a claimed one, which holds it back only
     * while that one is in delivery (R-MET-11, D-217); a batch in backoff after a failed attempt is not claimed, so it waits.
     */
    private static boolean anyWaiting(Queue queue) {
        Set<String> claimedKeys = new HashSet<>();
        for (Entry entry : queue.open.values()) {
            if (entry.claimed) {
                claimedKeys.addAll(entry.keys);
            }
        }
        return queue.open.values().stream().anyMatch(entry -> !entry.claimed && !entry.sharesKey(claimedKeys));
    }

    /** The keys that hold a request: the ordering keys, and {@code r:<realm>} for a batch with single-use keys, which a CIBA request awaits. */
    private static Set<String> holdKeys(SwitchyardBatch batch, Set<String> keys) {
        if (batch.singleUseKeys() == null || batch.singleUseKeys().isEmpty()) {
            return keys;
        }
        Set<String> hold = new HashSet<>(keys);
        hold.add("r:" + batch.realm());
        return Set.copyOf(hold);
    }

    // D-25: the prefixes keep user IDs, session IDs and single-use key hashes apart
    private static Set<String> keys(SwitchyardBatch batch) {
        Set<String> keys = new HashSet<>();
        batch.userIds().forEach(id -> keys.add("u:" + id));
        if (batch.sessionIds() != null) {
            batch.sessionIds().forEach(id -> keys.add("s:" + id));
        }
        if (batch.singleUseKeys() != null) {
            batch.singleUseKeys().forEach(hash -> keys.add("k:" + hash));
        }
        return Set.copyOf(keys);
    }

    private static boolean isLogout(SwitchyardItem item) {
        return SessionLogout.TYPE.equals(item.type()) || UserLogout.TYPE.equals(item.type()) || GrantRevoke.TYPE.equals(item.type());
    }

    // R-PRX-24: a user's deletion supersedes the user's snapshots as a logout supersedes sessions
    private static boolean supersedes(SwitchyardItem item) {
        return isLogout(item) || UserDelete.TYPE.equals(item.type());
    }

    private static boolean isUserSnapshot(SwitchyardItem item) {
        return switch (item.type()) {
            case UserUpsert.TYPE, FederatedUserUpsert.TYPE, UserSessions.TYPE, SessionSync.TYPE -> true;
            default -> false;
        };
    }

    private static boolean offline(Boolean offline) {
        return Boolean.TRUE.equals(offline);
    }

    private static ClearFields clear(SwitchyardItem item) {
        return item.clear() == null ? ClearFields.NONE : item.clear();
    }

    private static boolean isSync(SwitchyardItem item) {
        return SessionSync.TYPE.equals(item.type());
    }

    /**
     * R-PRX-24, R-PRX-25: whether the logout or deletion removes the item; {@code incoming} for an item of a batch being ingested,
     * which a pending deletion of its user also removes when the item is itself a deletion.
     */
    private static boolean removes(SwitchyardItem logout, SwitchyardItem item, boolean incoming) {
        if (UserDelete.TYPE.equals(logout.type())) {
            return Objects.equals(logout.userId(), item.userId())
                    && (isUserSnapshot(item) || incoming && UserDelete.TYPE.equals(item.type()));
        }
        return isSync(item) && removes(logout, item);
    }

    // R-PRX-24: whether the logout removes the snapshot's session
    private static boolean removes(SwitchyardItem logout, SwitchyardItem sync) {
        ClearFields l = clear(logout);
        ClearFields s = clear(sync);
        return switch (logout.type()) {
            case SessionLogout.TYPE -> Objects.equals(l.sessionId(), s.sessionId()) && offline(l.offline()) == offline(s.offline());
            case UserLogout.TYPE -> !offline(s.offline()) && Objects.equals(l.userId(), s.userId());
            case GrantRevoke.TYPE -> offline(s.offline()) && Objects.equals(l.userId(), s.userId())
                    && s.clientIds() != null && s.clientIds().stream().anyMatch(c -> Objects.equals(c, l.clientId()));
            default -> false;
        };
    }

    private static List<SwitchyardItem> without(List<SwitchyardItem> items, List<SwitchyardItem> logouts, boolean incoming) {
        return items.stream().filter(i -> logouts.stream().noneMatch(l -> removes(l, i, incoming))).toList();
    }

    private static SwitchyardBatch withItems(SwitchyardBatch batch, List<SwitchyardItem> items) {
        return new SwitchyardBatch(batch.schemaVersion(), batch.batchId(), batch.sourceCluster(), batch.sourceVersion(), batch.keyId(), batch.realm(), batch.createdAt(),
                batch.userIds(), batch.sessionIds(), batch.singleUseKeys(), items, batch.resync(), batch.unguarded());
    }

    /** R-PRX-24: drops from the batches queued for the logout's source cluster, and not yet claimed, the snapshots the logouts and deletions remove. */
    private void supersede(Queue queue, List<SwitchyardItem> logouts) {
        for (Entry entry : queue.open.values()) {
            if (entry.claimed) {
                continue;
            }
            List<SwitchyardItem> kept = without(entry.batch.items(), logouts, false);
            if (kept.size() != entry.batch.items().size()) {
                queue.droppedItems += entry.batch.items().size() - kept.size();
                entry.batch = withItems(entry.batch, kept);
            }
        }
    }

    /** R-PRX-25: drops the batch's snapshots, and deletions, that an open logout or deletion in the source cluster's queue removes, claimed ones included. */
    private SwitchyardBatch dropSuperseded(Queue origin, Queue target, SwitchyardBatch batch) {
        if (batch.items().stream().noneMatch(i -> isUserSnapshot(i) || UserDelete.TYPE.equals(i.type()))) {
            return batch;
        }
        List<SwitchyardItem> logouts = origin.open.values().stream().flatMap(e -> e.batch.items().stream())
                .filter(InMemoryEventStore::supersedes).toList();
        List<SwitchyardItem> kept = without(batch.items(), logouts, true);
        if (kept.size() == batch.items().size()) {
            return batch;
        }
        target.droppedItems += batch.items().size() - kept.size();
        return withItems(batch, kept);
    }

    /** R-PRX-27, D-55: queues all logouts (session, user, grant) for the cluster they came from, after every batch already queued there. */
    private void echo(Queue origin, SwitchyardBatch batch) {
        List<SwitchyardItem> logouts = batch.items().stream().filter(InMemoryEventStore::isLogout).toList();
        if (logouts.isEmpty()) {
            return;
        }
        List<String> userIds = logouts.stream().map(SwitchyardItem::userId).filter(Objects::nonNull).distinct().toList();
        List<String> sessionIds = logouts.stream().filter(l -> SessionLogout.TYPE.equals(l.type()))
                .map(l -> clear(l).sessionId()).distinct().toList();
        SwitchyardBatch echo = new SwitchyardBatch(batch.schemaVersion(), UUID.randomUUID(), batch.sourceCluster().peer(), batch.sourceVersion(),
                batch.keyId(), batch.realm(), clock.millis(), userIds, sessionIds, null, logouts, null, null);
        long seqId = sequencer.next();
        origin.open.put(seqId, new Entry(seqId, echo, 0, keys(echo), Context.root(), clock.instant()));
        origin.echoedLogouts += logouts.size();
    }

    @Override
    public List<QueuedBatch> claimNext(ClusterName target, int limit) {
        List<QueuedBatch> claimed = new ArrayList<>();
        synchronized (lock) {
            Instant now = clock.instant();
            Set<String> blocked = new HashSet<>();
            for (Entry entry : queues.get(target).open.values()) {
                if (entry.claimed) {
                    blocked.addAll(entry.keys);
                }
            }
            for (Entry entry : queues.get(target).open.values()) {
                if (claimed.size() >= limit) {
                    break;
                }
                if (entry.claimed) {
                    continue;
                }
                if (!entry.notBefore.isAfter(now) && !entry.sharesKey(blocked)) {
                    entry.claimed = true;
                    claimed.add(entry.view());
                }
                blocked.addAll(entry.keys);
            }
        }
        return claimed;
    }

    @Override
    public Optional<QueuedBatch> claim(ClusterName target, long seqId) {
        synchronized (lock) {
            Queue queue = queues.get(target);
            Entry wanted = queue.open.get(seqId);
            if (wanted == null || wanted.claimed || wanted.notBefore.isAfter(clock.instant())) {
                return Optional.empty();
            }
            for (Entry other : queue.open.headMap(seqId, true).values()) {
                if (other != wanted && other.sharesKey(wanted.keys)) {
                    return Optional.empty();
                }
            }
            for (Entry other : queue.open.tailMap(seqId, false).values()) {
                if (other.claimed && other.sharesKey(wanted.keys)) {
                    return Optional.empty();
                }
            }
            wanted.claimed = true;
            return Optional.of(wanted.view());
        }
    }

    @Override
    public void complete(long seqId, DeliveryOutcome outcome, String reason) {
        if (outcome != DeliveryOutcome.APPLIED && outcome != DeliveryOutcome.FAILED) {
            throw new IllegalArgumentException("Cannot complete with outcome " + outcome);
        }
        synchronized (lock) {
            Queue queue = queueOfClaimed(seqId);
            Entry entry = queue.open.remove(seqId);
            queue.openBytes -= entry.size;
            if (outcome == DeliveryOutcome.APPLIED) {
                queue.delivered++;
            } else {
                queue.failed.put(seqId, new FailedBatch(
                        seqId, entry.batch.batchId(), entry.batch.realm(), entry.batch.sourceCluster(), reason,
                        BatchSummary.of(entry.batch.batchId(), entry.batch.realm(), entry.batch.items()).resync()));
                queue.lastError = reason;
            }
        }
    }

    @Override
    public void release(long seqId, Duration backoff, String error) {
        synchronized (lock) {
            Queue queue = queueOfClaimed(seqId);
            Entry entry = queue.open.get(seqId);
            entry.claimed = false;
            Instant now = clock.instant();
            entry.notBefore = now.plus(backoff);
            if (entry.countedUntil == null) {
                entry.countedUntil = now;
            }
            queue.lastError = error;
        }
    }

    @Override
    public List<FailedBatch> expire(ClusterName target, boolean ready, Duration maxRetryTime) {
        List<FailedBatch> expired = new ArrayList<>();
        synchronized (lock) {
            Queue queue = queues.get(target);
            Instant now = clock.instant();
            boolean counts = ready && queue.lastReady && queue.lastCheck != null;
            for (Entry entry : List.copyOf(queue.open.values())) {
                if (entry.countedUntil == null) {
                    continue;
                }
                if (counts) {
                    Instant from = entry.countedUntil.isAfter(queue.lastCheck) ? entry.countedUntil : queue.lastCheck;
                    if (now.isAfter(from)) {
                        entry.failedFor = entry.failedFor.plus(Duration.between(from, now));
                    }
                }
                entry.countedUntil = now;
                if (!entry.claimed && entry.failedFor.compareTo(maxRetryTime) > 0) {
                    queue.open.remove(entry.seqId);
                    queue.openBytes -= entry.size;
                    String reason = "gave up after " + maxRetryTime + " of failing deliveries: " + queue.lastError;
                    FailedBatch failed = new FailedBatch(entry.seqId, entry.batch.batchId(), entry.batch.realm(), entry.batch.sourceCluster(), reason,
                            BatchSummary.of(entry.batch.batchId(), entry.batch.realm(), entry.batch.items()).resync());
                    queue.failed.put(entry.seqId, failed);
                    expired.add(failed);
                }
            }
            queue.lastCheck = now;
            queue.lastReady = ready;
        }
        return expired;
    }

    @Override
    public Set<Long> pendingSeqIds(ClusterName target) {
        return seqIds(target, false);
    }

    @Override
    public Set<Long> inFlightSeqIds(ClusterName target) {
        return seqIds(target, true);
    }

    private Set<Long> seqIds(ClusterName target, boolean claimed) {
        synchronized (lock) {
            return queues.get(target).open.values().stream().filter(e -> e.claimed == claimed)
                    .map(e -> e.seqId).collect(Collectors.toUnmodifiableSet());
        }
    }

    @Override
    public List<QueuedBatch> open(ClusterName target) {
        synchronized (lock) {
            return queues.get(target).open.values().stream().map(Entry::view).toList();
        }
    }

    @Override
    public boolean hasOpen(ClusterName target, Set<String> keys) {
        synchronized (lock) {
            return queues.get(target).open.values().stream().anyMatch(e -> e.holds(keys));
        }
    }

    @Override
    public Purged purge(ClusterName target) {
        synchronized (lock) {
            Queue queue = queues.get(target);
            long count = 0;
            Long from = null;
            Long to = null;
            for (Entry entry : List.copyOf(queue.open.values())) {
                if (entry.claimed) {
                    continue;
                }
                queue.open.remove(entry.seqId);
                queue.openBytes -= entry.size;
                count++;
                from = from == null ? entry.seqId : from;
                to = entry.seqId;
            }
            return new Purged(count, from, to);
        }
    }

    @Override
    public TargetStats stats(ClusterName target) {
        synchronized (lock) {
            Queue queue = queues.get(target);
            long inFlight = queue.open.values().stream().filter(e -> e.claimed).count();
            OptionalLong oldest = queue.open.isEmpty() ? OptionalLong.empty() : OptionalLong.of(queue.open.firstKey());
            Optional<Instant> oldestAccepted = queue.open.values().stream().map(e -> e.acceptedAt).min(Comparator.naturalOrder());
            return new TargetStats(queue.open.size() - inFlight, inFlight, queue.delivered, queue.failed.size(), queue.rejected,
                    queue.droppedItems, queue.echoedLogouts, queue.openBytes, oldest, oldestAccepted, queue.lastError);
        }
    }

    @Override
    public List<FailedBatch> failed(ClusterName target) {
        synchronized (lock) {
            return List.copyOf(queues.get(target).failed.values());
        }
    }

    private Queue queueOfClaimed(long seqId) {
        for (Queue queue : queues.values()) {
            Entry entry = queue.open.get(seqId);
            if (entry != null) {
                if (!entry.claimed) {
                    throw new IllegalStateException("Batch " + seqId + " is not claimed");
                }
                return queue;
            }
        }
        throw new IllegalStateException("Batch " + seqId + " is not open");
    }
}
