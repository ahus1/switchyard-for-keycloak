// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import io.opentelemetry.context.Context;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.jboss.logging.Logger;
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
 * <p>
 * With a spill directory, a target that may spill (see {@link Limits}) moves the batches that pass {@code memory-size} to encrypted segment files and reads
 * them back in {@code seqId} order, as a source that refills memory; every rule below sees only the batches in memory (R-PRX-68 … R-PRX-70, D-222).
 * Per target one writer thread and one reader thread, started at the first spill (D-224), share this lock with the callers:
 * <ul>
 * <li>A spilled batch gets its {@code seqId} and is handed to the writer under the lock, so the order of the files is the {@code seqId} order (R-PRX-78);
 * it is counted in {@code spilledBytes} from then until it is read back, and in {@code pending} of the stats.
 * <li>A target spills from the first batch that passes the memory size until the reader has read every batch back: it switches back to memory under the lock,
 * in the same section in which it adds the last batch, when no batch is handed off, written or unread, so no batch passes another (R-PRX-70).
 * <li>Each episode of spilling has its own {@link SegmentFiles}, deleted under the lock at its end, before a new episode may create files of the same names.
 * </ul>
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
        long memoryBytes;
        long lostBatches;
        final Spill spill = new Spill();
        long rejected;
        long droppedItems;
        long echoedLogouts;
        String lastError;
        Instant lastCheck;
        boolean lastReady;
    }

    private static final Logger LOG = Logger.getLogger(InMemoryEventStore.class);

    /** R-PRX-86: the batches that may wait for a target's writer. */
    static final int MAX_HANDOFFS = 10_000;

    /** What a target's writer takes in order; the parked keys of a cluster behind its spill will join the batches (D-226). */
    private sealed interface Work permits BatchWork {
    }

    private record BatchWork(long seqId, SwitchyardBatch batch, long size, Episode episode) implements Work {
    }

    /** One run of spilling of a target: from the first spilled batch until the reader has read every batch back, or the spill is lost. */
    private record Episode(SegmentFiles files, SegmentFiles.Reader reader) {
    }

    /** A batch in the spill that is not yet read back; the spill keeps what a regular entry needs besides the batch. */
    private record Spilled(long size, Instant acceptedAt, Set<String> holdKeys) {
    }

    /** The spill state of one target, guarded by the store's lock. */
    private static final class Spill {
        Episode episode;
        /** Episodes that ended or were lost, whose files the writer closes and deletes outside the lock. */
        final ArrayDeque<Episode> retired = new ArrayDeque<>();
        long nextSegment;
        final ArrayDeque<Work> handoffs = new ArrayDeque<>();
        final LinkedHashMap<Long, Spilled> spilled = new LinkedHashMap<>();
        long spilledBytes;
        long memorySize;
        long unread;
        boolean refilling;
        Thread writer;
        Thread reader;
    }

    private final Object lock = new Object();
    private final Sequencer sequencer;
    private final Clock clock;
    private final Map<ClusterName, Queue> queues = new EnumMap<>(ClusterName.class);
    private final Path spillDirectory;
    private final ObjectMapper mapper;
    private final List<BiConsumer<ClusterName, FailedBatch>> writeFailedListeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<ClusterName>> readBackListeners = new CopyOnWriteArrayList<>();
    private SpillCipher cipher;
    private boolean closed;

    // Seams for the tests: the bound of the hand-offs and the write of a buffer.
    int maxHandoffs = MAX_HANDOFFS;
    volatile SegmentFiles.ChannelWrite channelWrite;

    /** A store without a spill: every target is bounded by the memory size. */
    public InMemoryEventStore(Sequencer sequencer, Clock clock) {
        this(sequencer, clock, null, null);
    }

    /**
     * @param spillDirectory the prepared spill directory, or null when the spill is off
     * @param mapper         serialises the batches to the spill and parses them back, as the delivery serialises them (R-PRX-68)
     */
    public InMemoryEventStore(Sequencer sequencer, Clock clock, Path spillDirectory, ObjectMapper mapper) {
        this.sequencer = Objects.requireNonNull(sequencer);
        this.clock = Objects.requireNonNull(clock);
        this.spillDirectory = spillDirectory;
        this.mapper = mapper;
        for (ClusterName name : ClusterName.values()) {
            queues.put(name, new Queue());
        }
    }

    @Override
    public Stored store(SwitchyardBatch batch, long size, Limits limits, boolean draining, Context context) {
        Objects.requireNonNull(batch);
        synchronized (lock) {
            ClusterName target = batch.sourceCluster().peer();
            Queue queue = queues.get(target);
            Spill spill = queue.spill;
            boolean maySpill = limits.maySpill() && spillDirectory != null;
            // admission: all queued bytes, memory and disk, against the limit in force (R-DLV-10)
            if (queue.memoryBytes + spill.spilledBytes >= (maySpill ? limits.maxSize() : limits.memorySize())) {
                queue.rejected++;
                return Stored.rejected(Rejection.QUEUE_FULL);
            }
            // routing: a target that spills keeps spilling until the spill is read back, whatever the limits say now, so no batch passes another
            boolean toSpill = spill.episode != null || maySpill && queue.memoryBytes + size > limits.memorySize();
            if (toSpill && spill.handoffs.size() >= maxHandoffs) {
                queue.rejected++;
                return Stored.rejected(Rejection.WRITER_BEHIND);
            }
            Queue origin = queues.get(batch.sourceCluster());
            List<SwitchyardItem> logouts = batch.items().stream().filter(InMemoryEventStore::supersedes).toList();
            if (!logouts.isEmpty()) {
                supersede(origin, logouts);
            }
            SwitchyardBatch stored = dropSuperseded(origin, queue, batch);
            long seqId = sequencer.next();
            Set<String> keys = keys(batch);
            if (toSpill) {
                spill.memorySize = limits.memorySize();
                if (spill.episode == null) {
                    startEpisode(target, spill);
                }
                handOff(spill, seqId, stored, size, holdKeys(stored, keys));
            } else {
                Entry entry = new Entry(seqId, stored, size, keys, context, clock.instant());
                entry.fresh = !anyWaiting(queue);
                entry.draining = draining;
                queue.open.put(seqId, entry);
                queue.memoryBytes += size;
            }
            if (draining) {
                echo(origin, batch);
            }
            return Stored.accepted(seqId);
        }
    }

    private void handOff(Spill spill, long seqId, SwitchyardBatch batch, long size, Set<String> holdKeys) {
        spill.spilled.put(seqId, new Spilled(size, clock.instant(), holdKeys));
        spill.spilledBytes += size;
        spill.handoffs.add(new BatchWork(seqId, batch, size, spill.episode));
        lock.notifyAll();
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
        origin.echoedLogouts += logouts.size();
        Spill spill = origin.spill;
        if (spill.episode != null) {
            // behind the batches of the origin that spill, never ahead of them; like an echo in memory it has no size, and the writer bound does not refuse it
            handOff(spill, seqId, echo, 0, keys(echo));
            return;
        }
        origin.open.put(seqId, new Entry(seqId, echo, 0, keys(echo), Context.root(), clock.instant()));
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
            freed(queue, entry.size);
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
                    freed(queue, entry.size);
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
            Queue queue = queues.get(target);
            Set<Long> ids = queue.open.values().stream().filter(e -> e.claimed == claimed).map(e -> e.seqId).collect(Collectors.toCollection(HashSet::new));
            if (!claimed) {
                ids.addAll(queue.spill.spilled.keySet());
            }
            return Set.copyOf(ids);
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
            Queue queue = queues.get(target);
            return queue.open.values().stream().anyMatch(e -> e.holds(keys))
                    || queue.spill.spilled.values().stream().anyMatch(spilled -> spilled.holdKeys().stream().anyMatch(keys::contains));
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
                freed(queue, entry.size);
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
            Spill spill = queue.spill;
            long inFlight = queue.open.values().stream().filter(e -> e.claimed).count();
            OptionalLong oldest = !queue.open.isEmpty() ? OptionalLong.of(queue.open.firstKey())
                    : spill.spilled.isEmpty() ? OptionalLong.empty() : OptionalLong.of(spill.spilled.keySet().iterator().next());
            Optional<Instant> oldestAccepted = queue.open.values().stream().map(e -> e.acceptedAt).min(Comparator.naturalOrder());
            if (oldestAccepted.isEmpty() && !spill.spilled.isEmpty()) {
                oldestAccepted = Optional.of(spill.spilled.values().iterator().next().acceptedAt());
            }
            return new TargetStats(queue.open.size() - inFlight + spill.spilled.size(), inFlight, queue.delivered, queue.failed.size(), queue.rejected,
                    queue.droppedItems, queue.echoedLogouts, queue.memoryBytes + spill.spilledBytes, oldest, oldestAccepted,
                    queue.memoryBytes, spill.spilledBytes, spill.spilled.size(), queue.lostBatches, queue.lastError);
        }
    }

    @Override
    public List<FailedBatch> failed(ClusterName target) {
        synchronized (lock) {
            return List.copyOf(queues.get(target).failed.values());
        }
    }

    /** Frees a batch's bytes in memory, and asks the reader for more once memory is below half the memory size while the target spills (R-PRX-70). */
    private void freed(Queue queue, long size) {
        queue.memoryBytes -= size;
        wakeReader(queue.spill, queue);
    }

    private void wakeReader(Spill spill, Queue queue) {
        if (spill.episode != null && !spill.refilling && queue.memoryBytes < spill.memorySize / 2) {
            spill.refilling = true;
            lock.notifyAll();
        }
    }

    @Override
    public void onReadBack(Consumer<ClusterName> listener) {
        readBackListeners.add(listener);
    }

    @Override
    public void onWriteFailed(BiConsumer<ClusterName, FailedBatch> listener) {
        writeFailedListeners.add(listener);
    }

    private void startEpisode(ClusterName target, Spill spill) {
        if (cipher == null) {
            cipher = new SpillCipher();
        }
        SegmentFiles files = SegmentFiles.segments(spillDirectory, target.name(), cipher, spill.nextSegment);
        if (channelWrite != null) {
            files.channelWrite = channelWrite;
        }
        spill.episode = new Episode(files, files.reader());
        if (spill.writer == null) {
            Queue queue = queues.get(target);
            spill.writer = thread("writer", target, () -> writeLoop(target, queue));
            spill.reader = thread("reader", target, () -> readLoop(target, queue));
        }
    }

    private static Thread thread(String role, ClusterName target, Runnable body) {
        Thread thread = Thread.ofPlatform().name("switchyard-spill-" + role + "-" + target.name()).daemon().unstarted(body);
        thread.start();
        return thread;
    }

    /** Ends the episode once no batch is handed off, written or unread; the writer deletes its files outside the lock. */
    private void endIfDrained(Spill spill) {
        if (spill.episode != null && spill.spilled.isEmpty()) {
            retire(spill);
        }
    }

    /** A new episode numbers its segments after the last one of the retired, so it cannot meet files that are not yet deleted. */
    private void retire(Spill spill) {
        spill.nextSegment = Math.max(spill.nextSegment, spill.episode.files().nextFreeSegment());
        spill.retired.add(spill.episode);
        spill.episode = null;
        spill.refilling = false;
        spill.unread = 0;
        lock.notifyAll();
    }

    private static void dispose(Episode episode) {
        episode.reader().close();
        episode.files().deleteAll();
    }

    private void writeLoop(ClusterName target, Queue queue) {
        Spill spill = queue.spill;
        while (true) {
            Work work;
            Episode retired;
            synchronized (lock) {
                try {
                    while (!closed && spill.handoffs.isEmpty() && spill.retired.isEmpty()) {
                        lock.wait();
                    }
                } catch (InterruptedException e) {
                    finish(spill);
                    return;
                }
                if (closed) {
                    break;
                }
                retired = spill.retired.poll();
                work = retired == null ? spill.handoffs.peek() : null;
            }
            if (retired != null) {
                dispose(retired);
                continue;
            }
            Exception failure = null;
            switch (work) {
                case BatchWork batch -> {
                    try {
                        // the one write of a batch; its duration is the seam of the write-time metric (R-MET-23)
                        batch.episode().files().append(batch.seqId(), mapper.writeValueAsBytes(batch.batch()));
                    } catch (IOException | RuntimeException e) {
                        failure = e;
                    }
                }
            }
            FailedBatch failed = null;
            synchronized (lock) {
                if (closed) {
                    break;
                }
                BatchWork batch = (BatchWork) work;
                // a lost spill has dropped the hand-offs and counted the batch lost already
                if (batch.episode() == spill.episode) {
                    spill.handoffs.poll();
                    if (failure == null) {
                        spill.unread++;
                        wakeReader(spill, queue);
                        lock.notifyAll();
                    } else {
                        failed = writeFailed(queue, spill, batch, failure);
                    }
                }
            }
            if (failed != null) {
                for (BiConsumer<ClusterName, FailedBatch> listener : writeFailedListeners) {
                    listener.accept(target, failed);
                }
            }
        }
        finish(spill);
    }

    /** The writer owns its target's files: whenever it stops, even late after a write that was blocked at the shutdown, it closes and deletes them. */
    private void finish(Spill spill) {
        List<Episode> episodes = new ArrayList<>();
        synchronized (lock) {
            episodes.addAll(spill.retired);
            spill.retired.clear();
            if (spill.episode != null) {
                episodes.add(spill.episode);
                spill.episode = null;
            }
        }
        episodes.forEach(InMemoryEventStore::dispose);
    }

    /** R-PRX-79: frees the batch's accounting and counts it as failed, as a delivery that gives up is. */
    private FailedBatch writeFailed(Queue queue, Spill spill, BatchWork work, Exception cause) {
        spill.spilled.remove(work.seqId());
        spill.spilledBytes -= work.size();
        String reason = "the write to the spill failed: " + cause;
        FailedBatch failed = new FailedBatch(work.seqId(), work.batch().batchId(), work.batch().realm(), work.batch().sourceCluster(), reason,
                BatchSummary.of(work.batch().batchId(), work.batch().realm(), work.batch().items()).resync());
        queue.failed.put(work.seqId(), failed);
        queue.lastError = reason;
        endIfDrained(spill);
        return failed;
    }

    private void readLoop(ClusterName target, Queue queue) {
        Spill spill = queue.spill;
        while (true) {
            Episode episode;
            synchronized (lock) {
                try {
                    while (!closed && !(spill.episode != null && spill.refilling && spill.unread > 0)) {
                        lock.wait();
                    }
                } catch (InterruptedException e) {
                    return;
                }
                if (closed) {
                    return;
                }
                episode = spill.episode;
            }
            SegmentFiles.Record record = null;
            SwitchyardBatch batch = null;
            Exception failure = null;
            try {
                record = episode.reader().next();
                if (record == null) {
                    throw new IllegalStateException("the spill ends before a record that was written");
                }
                batch = mapper.readValue(record.payload(), SwitchyardBatch.class);
            } catch (Exception e) {
                failure = e;
            }
            synchronized (lock) {
                if (closed) {
                    return;
                }
                if (spill.episode != episode) {
                    continue;
                }
                Spilled spilled = failure == null ? spill.spilled.remove(record.seqId()) : null;
                if (spilled == null) {
                    lose(target, queue, failure != null ? failure : new IllegalStateException("record " + record.seqId() + " is not a batch handed off"));
                    continue;
                }
                spill.unread--;
                spill.spilledBytes -= spilled.size();
                queue.open.put(record.seqId(), new Entry(record.seqId(), batch, spilled.size(), keys(batch), Context.root(), spilled.acceptedAt()));
                queue.memoryBytes += spilled.size();
                if (queue.memoryBytes >= spill.memorySize) {
                    spill.refilling = false;
                }
                endIfDrained(spill);
            }
            readBackListeners.forEach(listener -> listener.accept(target));
        }
    }

    /**
     * R-PRX-80: a record that cannot be read, decrypted or parsed fails the target's spill: its unread batches are lost and counted, and its files are deleted by
     * the writer, outside the lock, once it has finished its current write, so the status of a later task shows the target as needing a new clone until a purge or a sleep clears it.
     */
    private void lose(ClusterName target, Queue queue, Exception cause) {
        Spill spill = queue.spill;
        long lost = spill.spilled.size();
        queue.lostBatches += lost;
        spill.spilled.clear();
        spill.spilledBytes = 0;
        spill.handoffs.clear();
        retire(spill);
        LOG.errorf("The spill of cluster %s cannot be read (%s); its %d unread batches are lost, and the cluster needs a new clone", target, cause, lost);
    }

    @Override
    public void close() {
        List<Thread> threads = new ArrayList<>();
        synchronized (lock) {
            closed = true;
            lock.notifyAll();
            for (Queue queue : queues.values()) {
                threads.add(queue.spill.writer);
                threads.add(queue.spill.reader);
            }
        }
        for (Thread thread : threads) {
            if (thread != null) {
                try {
                    thread.join(2000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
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
