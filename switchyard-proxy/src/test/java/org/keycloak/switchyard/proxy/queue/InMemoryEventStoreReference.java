// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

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
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.context.Context;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.proxy.common.QueuedBatch;
import org.keycloak.switchyard.proxy.common.Sequencer;

/**
 * The unindexed store of before 019, kept as the oracle of {@link EventStoreEquivalenceTest} (D-261); main code does not use it.
 * <p>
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
public final class InMemoryEventStoreReference implements SwitchyardEventStore {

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
        /** The failed delivery attempts of the batch, which the claimed batch carries to the backoff (R-PRX-108). */
        int failedAttempts;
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
            return new QueuedBatch(seqId, batch, context, acceptedAt, fresh, draining, failedAttempts);
        }
    }

    private static final class Queue {
        final ConcurrentSkipListMap<Long, Entry> open = new ConcurrentSkipListMap<>();
        final java.util.ArrayDeque<FailedBatch> failed = new java.util.ArrayDeque<>();
        long failedOmitted;
        long failedTotal;

        void fail(FailedBatch batch) {
            if (failed.size() == 100) {
                failed.removeFirst();
                failedOmitted++;
            }
            failed.addLast(batch);
            failedTotal++;
        }

        long clearFailed() {
            long open = failed.size() + failedOmitted;
            failed.clear();
            failedOmitted = 0;
            return open;
        }
        long delivered;
        long memoryBytes;
        final Spill spill = new Spill();
        long rejected;
        String lastError;
        Instant lastCheck;
        boolean lastReady;
    }

    private static final Logger LOG = Logger.getLogger(InMemoryEventStoreReference.class);

    /** R-PRX-86: the batches that may wait for a target's writer. */
    static final int MAX_HANDOFFS = 10_000;

    private record BatchWork(long seqId, SwitchyardBatch batch, long size, Episode episode, Map<String, String> trace) {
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
        final ArrayDeque<BatchWork> handoffs = new ArrayDeque<>();
        final LinkedHashMap<Long, Spilled> spilled = new LinkedHashMap<>();
        long spilledBytes;
        long memorySize;
        /** The last {@code switchyard.queue.max-size} that let the target spill; the writer writes no record that would take the queue beyond it. */
        long maxSize = Long.MAX_VALUE;
        long unread;
        boolean refilling;
        /** The spill was lost (R-PRX-80): the cluster stays behind it, whatever its queue holds, until a purge or a sleep clears it. */
        TargetStats.SpillFault fault;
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
    private final List<BiConsumer<ClusterName, Long>> writeTimeListeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<ClusterName>> readBackListeners = new CopyOnWriteArrayList<>();
    private SpillCipher cipher;
    private boolean closed;

    // Seams for the tests: the bound of the hand-offs and the write of a buffer.
    int maxHandoffs = MAX_HANDOFFS;
    volatile SegmentFiles.ChannelWrite channelWrite;

    /** A store without a spill: every target is bounded by the memory size. */
    public InMemoryEventStoreReference(Sequencer sequencer, Clock clock) {
        this(sequencer, clock, null, null);
    }

    /**
     * @param spillDirectory the prepared spill directory, or null when the spill is off
     * @param mapper         serialises the batches to the spill and parses them back, as the delivery serialises them (R-PRX-68)
     */
    public InMemoryEventStoreReference(Sequencer sequencer, Clock clock, Path spillDirectory, ObjectMapper mapper) {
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
        Stored stored;
        synchronized (lock) {
            stored = storeLocked(batch, size, limits, draining, context);
        }
        return stored;
    }

    private Stored storeLocked(SwitchyardBatch batch, long size, Limits limits, boolean draining, Context context) {
        ClusterName target = batch.sourceCluster().peer();
        Queue queue = queues.get(target);
        Spill spill = queue.spill;
        boolean maySpill = limits.maySpill() && spillDirectory != null;
        // admission: all queued bytes, memory and disk, against the limit in force (R-DLV-10)
        if (countedBytes(queue) + size + (maySpill ? SpillCipher.OVERHEAD : 0) > (maySpill ? limits.maxSize() : limits.memorySize())) {
            queue.rejected++;
            return Stored.rejected(Rejection.QUEUE_FULL);
        }
        // routing: a target that spills keeps spilling until the spill is read back, whatever the limits say now, so no batch passes another
        boolean toSpill = spill.episode != null || maySpill && queue.memoryBytes + size > limits.memorySize();
        if (toSpill && spill.handoffs.size() >= maxHandoffs) {
            queue.rejected++;
            return Stored.rejected(Rejection.WRITER_BEHIND);
        }
        long seqId = sequencer.next();
        Set<String> keys = keys(batch);
        if (toSpill) {
            spill.memorySize = limits.memorySize();
            spill.maxSize = limits.maxSize();
            if (spill.episode == null) {
                startEpisode(target, spill);
            }
            handOff(spill, seqId, batch, size, holdKeys(batch, keys), context);
        } else {
            Entry entry = new Entry(seqId, batch, size, keys, context, clock.instant());
            entry.fresh = !anyWaiting(queue);
            entry.draining = draining;
            queue.open.put(seqId, entry);
            queue.memoryBytes += size;
        }
        return Stored.accepted(seqId);
    }

    /**
     * The bytes that count against the queue's limit (R-DLV-10), so memory and disk together stay within it: the batches in memory; each spilled batch as
     * its record, with the bytes the record adds, written yet or not; the records already read back from segments not yet deleted, which counts a batch
     * read back into memory twice until the reader deletes its segment; the files of ended episodes not yet deleted; and the key file.
     */
    private static long countedBytes(Queue queue) {
        Spill spill = queue.spill;
        long bytes = queue.memoryBytes + spill.spilledBytes + spill.spilled.size() * (long) SpillCipher.OVERHEAD;
        if (spill.episode != null) {
            SegmentFiles files = spill.episode.files();
            bytes += Math.max(0, files.diskBytes() - files.unreadBytes());
        }
        for (Episode retired : spill.retired) {
            bytes += retired.files().diskBytes();
        }
        return bytes;
    }

    private void handOff(Spill spill, long seqId, SwitchyardBatch batch, long size, Set<String> holdKeys, Context context) {
        spill.spilled.put(seqId, new Spilled(size, clock.instant(), holdKeys));
        spill.spilledBytes += size;
        spill.handoffs.add(new BatchWork(seqId, batch, size, spill.episode, SpillPayload.headers(context)));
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

    @Override
    public List<QueuedBatch> claimNext(ClusterName target, int limit) {
        List<QueuedBatch> claimed = new ArrayList<>();
        synchronized (lock) {
            Instant now = clock.instant();
            Set<String> blocked = new HashSet<>();
            if (queues.get(target).spill.fault != null) {
                return claimed;
            }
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
            if (wanted == null || queue.spill.fault != null || wanted.claimed || wanted.notBefore.isAfter(clock.instant())) {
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
                queue.fail(FailedBatch.of(seqId, entry.batch, reason, null));
                queue.lastError = reason;
            }
        }
    }

    @Override
    public void applied(long seqId, List<org.keycloak.switchyard.common.ApplyAnswer.Listing> listed) {
        complete(seqId, DeliveryOutcome.APPLIED, null);
    }

    @Override
    public void returned(long seqId, List<org.keycloak.switchyard.common.CrossingChange> changes) {
        synchronized (lock) {
            Queue queue = queueOfClaimed(seqId);
            freed(queue, queue.open.remove(seqId).size);
        }
    }

    @Override
    public void release(long seqId, Duration backoff, String error) {
        synchronized (lock) {
            Queue queue = queueOfClaimed(seqId);
            Entry entry = queue.open.get(seqId);
            entry.claimed = false;
            entry.failedAttempts++;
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
                    FailedBatch failed = FailedBatch.of(entry.seqId, entry.batch, reason, null);
                    queue.fail(failed);
                    expired.add(failed);
                }
            }
            queue.lastCheck = now;
            queue.lastReady = ready;
        }
        return expired;
    }

    @Override
    public List<QueuedBatch> open(ClusterName target) {
        synchronized (lock) {
            return queues.get(target).open.values().stream().map(Entry::view).toList();
        }
    }

    @Override
    public java.util.Optional<java.util.concurrent.CompletionStage<Void>> blocking(ClusterName target, Set<String> keys) {
        return hasOpen(target, keys) ? java.util.Optional.of(new java.util.concurrent.CompletableFuture<>()) : java.util.Optional.empty();
    }

    private boolean hasOpen(ClusterName target, Set<String> keys) {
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
            Spill spill = queue.spill;
            for (Long seqId : spill.spilled.keySet()) {
                count++;
                from = from == null ? seqId : Math.min(from, seqId);
                to = to == null ? seqId : Math.max(to, seqId);
            }
            spill.spilled.clear();
            spill.spilledBytes = 0;
            spill.unread = 0;
            spill.handoffs.removeIf(work -> work instanceof BatchWork);
            if (spill.episode != null) {
                retire(spill);
            }
            return new Purged(count, from, to, queue.clearFailed());
        }
    }

    @Override
    public long clearFailed(ClusterName target) {
        synchronized (lock) {
            return queues.get(target).clearFailed();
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
            return new TargetStats(queue.open.size() - inFlight + spill.spilled.size(), inFlight, queue.delivered, queue.failedTotal, queue.failedOmitted, queue.failed.size() + queue.failedOmitted, queue.rejected,
                    countedBytes(queue), oldest, oldestAccepted,
                    queue.memoryBytes, spill.spilledBytes, spill.episode == null ? 0 : spill.episode.files().diskBytes(), spill.episode == null ? 0 : spill.episode.files().unreadBytes(), spill.spilled.size(), spill.episode != null, spill.fault,
                    queue.lastError);
        }
    }

    @Override
    public List<FailedBatch> failed(ClusterName target) {
        synchronized (lock) {
            return List.copyOf(queues.get(target).failed);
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

    @Override
    public void onSpillWrite(BiConsumer<ClusterName, Long> listener) {
        writeTimeListeners.add(listener);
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
            BatchWork work;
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
                // stays in the deque, and counted, until its files are deleted
                retired = spill.retired.peek();
                work = retired == null ? spill.handoffs.peek() : null;
            }
            if (retired != null) {
                dispose(retired);
                synchronized (lock) {
                    spill.retired.remove(retired);
                }
                continue;
            }
            Exception failure = null;
            long started = System.nanoTime();
            try {
                byte[] payload = SpillPayload.encode(work.trace(), mapper.writeValueAsBytes(work.batch()));
                checkRoom(queue, payload.length + (long) SpillCipher.OVERHEAD);
                // the one write of a batch; its duration is the seam of the write-time metric (R-MET-23)
                work.episode().files().append(work.seqId(), 0, Instant.EPOCH, payload);
            } catch (IOException | RuntimeException e) {
                failure = e;
            }
            long nanos = System.nanoTime() - started;
            writeTimeListeners.forEach(listener -> listener.accept(target, nanos));
            FailedBatch failed = null;
            synchronized (lock) {
                if (closed) {
                    break;
                }
                // a lost spill has dropped the hand-offs and counted the batch lost already
                if (work.episode() == spill.episode) {
                    spill.handoffs.poll();
                    if (failure == null) {
                        spill.unread++;
                        wakeReader(spill, queue);
                        lock.notifyAll();
                    } else {
                        failed = writeFailed(queue, spill, work, failure);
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

    /**
     * The hard bound of the spill (R-DLV-10): a record that would take the queue's memory and the files of its spill on disk beyond the maximum fails as a
     * write to a full disk would, whatever admission reserved for it, as its record can be larger than the ingested batch.
     */
    private void checkRoom(Queue queue, long recordBytes) throws IOException {
        synchronized (lock) {
            Spill spill = queue.spill;
            long bytes = queue.memoryBytes + recordBytes;
            if (spill.episode != null) {
                bytes += spill.episode.files().diskBytes();
            }
            for (Episode retired : spill.retired) {
                bytes += retired.files().diskBytes();
            }
            if (bytes > spill.maxSize) {
                throw new IOException("the record of " + recordBytes + " bytes would take the queue to " + bytes + " bytes, beyond switchyard.queue.max-size of "
                        + spill.maxSize + " bytes");
            }
        }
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
        episodes.forEach(InMemoryEventStoreReference::dispose);
    }

    /** R-PRX-79: frees the batch's accounting and counts it as failed, as a delivery that gives up is. */
    private FailedBatch writeFailed(Queue queue, Spill spill, BatchWork work, Exception cause) {
        spill.spilled.remove(work.seqId());
        spill.spilledBytes -= work.size();
        String reason = "the write to the spill failed: " + cause;
        FailedBatch failed = FailedBatch.of(work.seqId(), work.batch(), reason, null);
        queue.fail(failed);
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
                    while (!closed && !(spill.fault == null && spill.episode != null && spill.refilling && spill.unread > 0)) {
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
            Context context = Context.root();
            Exception failure = null;
            try {
                record = episode.reader().next();
                if (record == null) {
                    throw new IllegalStateException("the spill ends before a record that was written");
                }
                SpillPayload.Decoded decoded = SpillPayload.decode(record.payload());
                context = decoded.context();
                batch = mapper.readValue(record.payload(), decoded.jsonOffset(), record.payload().length - decoded.jsonOffset(), SwitchyardBatch.class);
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
                    fault(target, queue, failure != null ? failure : new IllegalStateException("record " + record.seqId() + " is not a batch handed off"));
                    continue;
                }
                spill.unread--;
                spill.spilledBytes -= spilled.size();
                queue.open.put(record.seqId(), new Entry(record.seqId(), batch, spilled.size(), keys(batch), context, spilled.acceptedAt()));
                queue.memoryBytes += spilled.size();
                if (queue.memoryBytes >= spill.memorySize) {
                    spill.refilling = false;
                }
                endIfDrained(spill);
            }
            readBackListeners.forEach(listener -> listener.accept(target));
        }
    }

    /** R-PRX-80: a record that cannot be read latches a fault: the queue keeps what it holds and delivers nothing until the controller restarts. */
    private void fault(ClusterName target, Queue queue, Exception cause) {
        Spill spill = queue.spill;
        spill.fault = new TargetStats.SpillFault(String.valueOf(cause), clock.instant(), spill.spilled.size());
        lock.notifyAll();
        LOG.errorf("The spill of cluster %s cannot be read (%s); delivery to %s stops with %d unread batches until the controller restarts", target, cause, target,
                spill.spilled.size());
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
