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
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.context.Context;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.ApplyAnswer;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CrossingChange;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.MissingReference;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.proxy.common.QueuedBatch;
import org.keycloak.switchyard.proxy.common.Sequencer;
import org.keycloak.switchyard.proxy.queue.OutcomeLedger.Ref;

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
        /** The failed delivery attempts of the batch, which the claimed batch carries to the backoff (R-PRX-108). */
        int failedAttempts;
        boolean fresh;
        boolean draining;
        /** Completes with the end of the entry, after the store has left its lock (R-PRX-96, R-PRX-97). */
        final CompletableFuture<Void> ended = new CompletableFuture<>();

        Entry(long seqId, SwitchyardBatch batch, long size, Set<String> keys, Context context, Instant acceptedAt) {
            this.acceptedAt = acceptedAt;
            this.context = context;
            this.seqId = seqId;
            this.batch = batch;
            this.size = size;
            this.keys = keys;
            this.holdKeys = holdKeys(batch, keys);
        }

        QueuedBatch view() {
            return new QueuedBatch(seqId, batch, context, acceptedAt, fresh, draining, failedAttempts);
        }
    }

    private static final Comparator<Entry> BY_SEQ = Comparator.comparingLong(e -> e.seqId);
    private static final Comparator<Entry> BY_NOT_BEFORE = Comparator.<Entry, Instant>comparing(e -> e.notBefore).thenComparingLong(e -> e.seqId);

    /** How an entry ends (D-258). */
    private enum End {
        APPLIED, FAILED, EXPIRED, PURGED, ENDED_EPOCH, RETURNED
    }

    private static final class Queue {
        final ClusterName target;
        final ConcurrentSkipListMap<Long, Entry> open = new ConcurrentSkipListMap<>();
        /** The entries of each hold key in {@code seqId} order; an entry is ready when it heads the chain of each of its ordering keys (D-256). */
        final Map<String, TreeSet<Entry>> chains = new HashMap<>();
        /** The unclaimed entries that head all their chains and are not in backoff. */
        final TreeSet<Entry> ready = new TreeSet<>(BY_SEQ);
        /** The unclaimed entries after a failed attempt, which head all their chains; {@code claimNext} moves the due ones to {@code ready} (D-260). */
        final TreeSet<Entry> backoff = new TreeSet<>(BY_NOT_BEFORE);
        /** Every failed batch since the start (R-STA-1). */
        long failedTotal;

        /** The entries with failed attempts, whose time {@code expire} counts (R-PRX-92). */
        final TreeSet<Entry> failing = new TreeSet<>(BY_SEQ);
        /** Running counts of the entries in memory: unclaimed and claimed ones, with their bytes, and the bytes of {@code failing}. */
        long pendingCount;
        long inFlightCount;
        long pendingBytes;
        long inFlightBytes;
        long failingBytes;
        long delivered;
        long memoryBytes;
        final Spill spill = new Spill();
        long rejected;
        /** Whether the queue refuses batches until its bytes fall below three quarters of its limit (R-DLV-36); cleared with the queue by a purge. */
        boolean refusing;
        /** When the queue began to refuse batches, or null while it accepts them; judged at each refusal and each check (R-STA-51). */
        Instant refusingSince;
        /** When the queue last refused a batch for lack of room or because the spill's writer is behind, or null since the queue was created or purged. */
        Instant lastRefusal;
        /** The limits of the last batch offered, for a check before any provider is set. */
        Limits lastLimits;
        String lastError;
        Instant lastCheck;
        boolean lastReady;

        Queue(ClusterName target) {
            this.target = target;
        }
    }

    private static final Logger LOG = Logger.getLogger(InMemoryEventStore.class);
    private static final long READ_BACK_HEADROOM = 16L * 1024 * 1024;

    /** R-PRX-86: the batches that may wait for a target's writer. */
    static final int MAX_HANDOFFS = 10_000;
    /** The bytes an outcome waiting for a slot counts against its queue: its identifiers and the failures of a negative one, as an estimate (R-DLV-31). */
    static final int UNSLOTTED_BYTES = 256;

    /** What a target's writer takes in order: the spilled batches of the target. */
    private record BatchWork(long seqId, SwitchyardBatch batch, long size, Instant acceptedAt, Episode episode, Map<String, String> trace) {
    }

    /** One run of spilling of a target: from the first spilled batch until the reader has read every batch back, or the spill is lost. */
    private record Episode(SegmentFiles files, SegmentFiles.Reader reader) {
    }

    /** What the spill keeps of one record that is written and not yet read back: what its header says (D-280). */
    private record Meta(long seqId, long size, Instant acceptedAt) {
    }

    /** The spill state of one target, guarded by the store's lock. */
    private static final class Spill {
        Episode episode;
        /** Episodes that ended or were lost, whose files the writer closes and deletes outside the lock. */
        final ArrayDeque<Episode> retired = new ArrayDeque<>();
        long nextSegment;
        final ArrayDeque<BatchWork> handoffs = new ArrayDeque<>();
        /** The batches handed to the writer and not yet read back, and their sizes (R-PRX-106): the spill keeps counters, not data per batch. */
        long spilledCount;
        long spilledBytes;
        long lastWrittenSeqId = Long.MIN_VALUE;
        /** The first written record not yet read back; the writer sets it when it writes a record while none is unread, and the reader when it moves on (D-279). */
        Meta head;
        /** The record after {@code head}, set by the writer only when it writes a record while exactly one is unread, for a record written after the reader's peek. */
        Meta next;
        long memorySize;
        /** The last {@code switchyard.queue.max-size} that let the target spill; the writer writes no record that would take the queue beyond it. */
        long maxSize = Long.MAX_VALUE;
        long unread;
        boolean refilling;
        /** A record could not be read (R-PRX-80): the queue delivers nothing until the controller restarts. */
        TargetStats.SpillFault fault;
        /** The recording epochs of the spilled batches, so that the spill is discarded as a whole when the established epoch is none of them (R-DLV-33). */
        final Set<String> epochs = new HashSet<>();
        Thread writer;
        Thread reader;
    }

    private final Object lock = new Object();
    /** Test seam: runs in the reader after it peeked at the next record and before it takes the lock (D-279). */
    Runnable afterPeek = () -> {
    };
    /** The futures of the entries that ended under the lock and are not completed yet. */
    private final List<CompletableFuture<Void>> ended = new ArrayList<>();
    private final Sequencer sequencer;
    private final Clock clock;
    private volatile Function<ClusterName, Limits> limitsInForce;
    private final Map<ClusterName, Queue> queues = new EnumMap<>(ClusterName.class);
    /** The incarnation ID per target queue, read and replaced under the lock (R-DLV-29, R-PRX-37). */
    private final Map<ClusterName, String> queueIds = new EnumMap<>(ClusterName.class);
    private final Path spillDirectory;
    private final ObjectMapper mapper;
    private final List<BiConsumer<ClusterName, FailedBatch>> writeFailedListeners = new CopyOnWriteArrayList<>();
    private final List<BiConsumer<ClusterName, Long>> writeTimeListeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<ClusterName>> readBackListeners = new CopyOnWriteArrayList<>();
    private SpillCipher cipher;
    private boolean closed;
    /** Tracks the original items through the queue (R-DLV-30, D-361); staged, so the production store runs without it until the switch-over. */
    private OutcomeLedger ledger;
    /** Whether the store follows an established epoch, and which one, guarded by the lock (R-DLV-33); until then it discards no batch for its epoch. */
    private boolean followsEpoch;
    private String establishedEpoch;

    // Seams for the tests: the bound of the hand-offs and the write of a buffer.
    public int maxHandoffs = MAX_HANDOFFS;
    public volatile SegmentFiles.ChannelWrite channelWrite;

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
            queues.put(name, new Queue(name));
            queueIds.put(name, UUID.randomUUID().toString());
        }
    }

    @Override
    public Stored store(SwitchyardBatch batch, long size, Limits limits, boolean draining, Context context) {
        Objects.requireNonNull(batch);
        Stored stored;
        synchronized (lock) {
            stored = storeLocked(batch, size, limits, draining, context);
        }
        flush();
        return stored;
    }

    @Override
    public Stored store(SwitchyardBatch batch, long size, Limits limits, boolean draining, Context context, Admission admission) {
        Objects.requireNonNull(batch);
        Objects.requireNonNull(admission);
        Stored stored;
        synchronized (lock) {
            // R-ING-10: the incarnation is checked in the same step as the admission, so a purge cannot slip between them
            String queueId = queueIds.get(batch.sourceCluster().peer());
            Rejection refused = admission.check(queueId);
            if (refused != null) {
                return Stored.rejected(refused).withQueueId(queueId);
            }
            stored = storeLocked(batch, size, limits, draining, context).withQueueId(queueId);
        }
        flush();
        return stored;
    }

    @Override
    public void limitsInForce(Function<ClusterName, Limits> limits) {
        this.limitsInForce = limits;
    }

    @Override
    public boolean accepting(ClusterName target) {
        return admission(target).accepting();
    }

    @Override
    public QueueAdmission admission(ClusterName target) {
        synchronized (lock) {
            Queue queue = queues.get(target);
            Function<ClusterName, Limits> provider = limitsInForce;
            Limits limits = provider == null ? queue.lastLimits : provider.apply(target);
            if (queue.refusing && limits != null) {
                clearBelowWatermark(queue, limits);
            }
            boolean accepting = !queue.refusing && !writerBehind(queue);
            if (accepting) {
                queue.refusingSince = null;
            } else if (queue.refusingSince == null) {
                queue.refusingSince = clock.instant();
            }
            return new QueueAdmission(accepting, queue.refusingSince, queue.lastRefusal);
        }
    }

    /** Counts a batch refused for lack of room or because the spill's writer is behind, and notes when the refusal began and when it last happened. */
    private void refused(Queue queue) {
        Instant now = clock.instant();
        queue.rejected++;
        queue.lastRefusal = now;
        if (queue.refusingSince == null) {
            queue.refusingSince = now;
        }
    }

    /** The spill's writer has too many batches waiting for it, which refuses batches without a watermark of its own (R-DLV-36, R-PRX-86). */
    private boolean writerBehind(Queue queue) {
        Spill spill = queue.spill;
        return spill.episode != null && spill.handoffs.size() + (ledger == null ? 0 : ledger.spillFailuresHeld(queue.target.peer())) >= maxHandoffs;
    }

    private long limitBytes(Limits limits) {
        return limits.maySpill() && spillDirectory != null ? limits.maxSize() : limits.memorySize();
    }

    private void clearBelowWatermark(Queue queue, Limits limits) {
        if (countedBytes(queue) * 4 < limitBytes(limits) * 3) {
            queue.refusing = false;
        }
    }

    /** Tracks what becomes of the original items of the batches stored from now on. */
    public void trackOutcomes(OutcomeLedger ledger) {
        synchronized (lock) {
            this.ledger = ledger;
        }
    }

    @Override
    public void answeredDirectly(SwitchyardBatch batch) {
        synchronized (lock) {
            if (ledger != null) {
                ledger.answeredDirectly(batch);
            }
        }
    }

    @Override
    public String queueId(ClusterName target) {
        synchronized (lock) {
            return queueIds.get(target);
        }
    }

    @Override
    public Direction direction(ClusterName source) {
        ClusterName target = source.peer();
        synchronized (lock) {
            Queue queue = queues.get(target);
            // the ledger is read under the store's lock, as the store changes it, so work moving from the queue to its outcome is seen in one of them
            boolean idle = queue.pendingCount == 0 && queue.inFlightCount == 0 && queue.spill.spilledCount == 0 && queue.spill.fault == null
                    && (ledger == null || ledger.idle(source));
            return new Direction(queueIds.get(target), idle);
        }
    }

    /** Completes the futures of the entries that ended under the lock, outside it, so no waiter's code runs under it (R-PRX-97). */
    private void flush() {
        List<CompletableFuture<Void>> done;
        synchronized (lock) {
            if (ended.isEmpty()) {
                return;
            }
            done = List.copyOf(ended);
            ended.clear();
        }
        done.forEach(future -> future.complete(null));
    }

    private Stored storeLocked(SwitchyardBatch batch, long size, Limits limits, boolean draining, Context context) {
        ClusterName target = batch.sourceCluster().peer();
        Queue queue = queues.get(target);
        Spill spill = queue.spill;
        boolean maySpill = limits.maySpill() && spillDirectory != null;
        queue.lastLimits = limits;
        // while the target may spill, one batch of the largest size stays free, so the read-back has room (R-PRX-105, D-273)
        long reserve = maySpill ? SpillCipher.OVERHEAD + READ_BACK_HEADROOM : 0;
        // a batch that would not fit into an empty queue is no matter of room, and no other batch waits for it (R-DLV-37)
        if (size + reserve > limitBytes(limits)) {
            return Stored.rejected(Rejection.TOO_LARGE);
        }
        if (queue.refusing) {
            clearBelowWatermark(queue, limits);
        }
        // admission: all queued bytes, memory and disk, against the limit in force (R-DLV-10)
        if (queue.refusing || countedBytes(queue) + size + reserve > limitBytes(limits)) {
            queue.refusing = true;
            refused(queue);
            return Stored.rejected(Rejection.QUEUE_FULL);
        }
        // routing: a target that spills keeps spilling until the spill is read back, whatever the limits say now, so no batch passes another
        boolean toSpill = spill.episode != null || maySpill && queue.memoryBytes + size > limits.memorySize();
        if (toSpill && spill.handoffs.size() + (ledger == null ? 0 : ledger.spillFailuresHeld(batch.sourceCluster())) >= maxHandoffs) {
            refused(queue);
            return Stored.rejected(Rejection.WRITER_BEHIND);
        }
        if (ledger != null) {
            ledger.accepted(batch);
        }
        long seqId = sequencer.next();
        Set<String> keys = keys(batch);
        if (toSpill) {
            spill.memorySize = limits.memorySize();
            spill.maxSize = limits.maxSize();
            if (spill.episode == null) {
                startEpisode(target, spill);
            }
            handOff(spill, seqId, batch, size, context);
        } else {
            Entry entry = new Entry(seqId, batch, size, keys, context, clock.instant());
            entry.fresh = !anyWaiting(queue);
            entry.draining = draining;
            enter(queue, entry);
            queue.memoryBytes += size;
        }
        return Stored.accepted(seqId);
    }

    /**
     * The bytes that count against the queue's limit (R-DLV-10), so memory and disk together stay within it: the batches in memory; each spilled batch as
     * its record, with the bytes the record adds, written yet or not; the records already read back from segments not yet deleted, which counts a batch
     * read back into memory twice until the reader deletes its segment; the files of ended episodes not yet deleted;
     * and the outcomes waiting for a slot.
     */
    private long countedBytes(Queue queue) {
        Spill spill = queue.spill;
        long bytes = queue.memoryBytes + spill.spilledBytes + spill.spilledCount * (long) SpillCipher.OVERHEAD;
        if (ledger != null) {
            // R-DLV-31: an outcome that settled without a slot waits in memory for one, so it counts as part of its queue
            bytes += ledger.unslotted(queue.target.peer()) * (long) UNSLOTTED_BYTES;
        }
        if (spill.episode != null) {
            SegmentFiles files = spill.episode.files();
            bytes += Math.max(0, files.diskBytes() - files.unreadBytes());
        }
        for (Episode retired : spill.retired) {
            bytes += retired.files().diskBytes();
        }
        return bytes;
    }

    private void handOff(Spill spill, long seqId, SwitchyardBatch batch, long size, Context context) {
        spill.spilledCount++;
        spill.spilledBytes += size;
        spill.epochs.add(batch.recordingEpoch());
        spill.handoffs.add(new BatchWork(seqId, batch, size, clock.instant(), spill.episode, SpillPayload.headers(context)));
        lock.notifyAll();
    }

    /** The first batch of the spill: the first record not yet read back, otherwise the first batch waiting for the writer; null when there is none. */
    private static Meta firstSpilled(Spill spill) {
        if (spill.unread > 0 && spill.head != null) {
            return spill.head;
        }
        BatchWork first = spill.handoffs.peek();
        return first == null ? null : new Meta(first.seqId(), first.size(), first.acceptedAt());
    }

    /** The seqId of the last batch of the spill: the last batch waiting for the writer, otherwise the last one written; only for a spill that holds batches. */
    private static long lastSpilledSeqId(Spill spill) {
        BatchWork last = spill.handoffs.peekLast();
        return last == null ? spill.lastWrittenSeqId : last.seqId();
    }

    private static void clearSpilled(Spill spill) {
        spill.spilledCount = 0;
        spill.epochs.clear();
        spill.spilledBytes = 0;
        spill.head = null;
        spill.next = null;
    }

    /** Whether a batch of the queue waits for delivery: one can be claimed now or is in backoff (R-MET-11, D-263). */
    private static boolean anyWaiting(Queue queue) {
        return !queue.ready.isEmpty() || !queue.backoff.isEmpty();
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

    /** An entry joins the queue after every entry already there, as entries come in {@code seqId} order (R-PRX-99). */
    private void enter(Queue queue, Entry entry) {
        queue.open.put(entry.seqId, entry);
        queue.pendingCount++;
        queue.pendingBytes += entry.size;
        for (String key : entry.holdKeys) {
            queue.chains.computeIfAbsent(key, k -> new TreeSet<>(BY_SEQ)).add(entry);
        }
        makeReady(queue, entry);
    }

    private static boolean headsChains(Queue queue, Entry entry) {
        return entry.keys.stream().allMatch(key -> queue.chains.get(key).first() == entry);
    }

    /** Puts an unclaimed entry that heads all its chains into {@code ready}, or into {@code backoff} while it waits for a retry. */
    private void makeReady(Queue queue, Entry entry) {
        if (entry.claimed || !headsChains(queue, entry)) {
            return;
        }
        if (entry.notBefore.isAfter(clock.instant())) {
            queue.backoff.add(entry);
        } else {
            queue.ready.add(entry);
        }
    }

    private static void claimed(Queue queue, Entry entry) {
        entry.claimed = true;
        queue.pendingCount--;
        queue.pendingBytes -= entry.size;
        queue.inFlightCount++;
        queue.inFlightBytes += entry.size;
    }

    private static void promoteDue(Queue queue, Instant now) {
        while (!queue.backoff.isEmpty() && !queue.backoff.first().notBefore.isAfter(now)) {
            queue.ready.add(queue.backoff.pollFirst());
        }
    }

    /** D-258: the one end of an entry, which keeps the indexes consistent; the entries behind it that now head all their chains become ready. */
    private void end(Queue queue, Entry entry, End how) {
        end(queue, entry, how, List.of(), List.of());
    }

    private void end(Queue queue, Entry entry, End how, List<ApplyAnswer.Listing> lists, List<CrossingChange> changes) {
        end(queue, entry, how, lists, changes, null);
    }

    private void end(Queue queue, Entry entry, End how, List<ApplyAnswer.Listing> lists, List<CrossingChange> changes, MissingReference.Refusal missing) {
        ended.add(entry.ended);
        queue.open.remove(entry.seqId);
        queue.ready.remove(entry);
        queue.backoff.remove(entry);
        if (entry.claimed) {
            queue.inFlightCount--;
            queue.inFlightBytes -= entry.size;
        } else {
            queue.pendingCount--;
            queue.pendingBytes -= entry.size;
        }
        if (queue.failing.remove(entry)) {
            queue.failingBytes -= entry.size;
        }
        for (String key : entry.holdKeys) {
            TreeSet<Entry> chain = queue.chains.get(key);
            chain.remove(entry);
            if (chain.isEmpty()) {
                queue.chains.remove(key);
            }
        }
        for (String key : entry.keys) {
            TreeSet<Entry> chain = queue.chains.get(key);
            if (chain != null) {
                Entry head = chain.first();
                if (!queue.ready.contains(head) && !queue.backoff.contains(head)) {
                    makeReady(queue, head);
                }
            }
        }
        freed(queue, entry.size);
        if (how == End.APPLIED) {
            queue.delivered++;
        }
        if (ledger != null && how != End.PURGED && how != End.ENDED_EPOCH) {
            List<Ref> refs = OutcomeLedger.refs(entry.batch, entry.batch.items());
            String reason = switch (how) {
                case APPLIED, RETURNED -> null;
                case EXPIRED -> "expired";
                default -> "delivery failed";
            };
            if (how == End.RETURNED && missing != null) {
                ledger.returned(refs, missingByObligation(entry.batch, missing));
            } else if (how == End.RETURNED) {
                ledger.returned(refs, changes);
            } else if (how == End.APPLIED) {
                ledger.applied(refs, lists);
            } else {
                ledger.fail(refs, reason);
            }
        }
    }

    @Override
    public List<QueuedBatch> claimNext(ClusterName target, int limit) {
        List<QueuedBatch> claimed = new ArrayList<>();
        Purged discarded;
        synchronized (lock) {
            Queue queue = queues.get(target);
            if (queue.spill.fault != null) {
                return claimed;
            }
            promoteDue(queue, clock.instant());
            discarded = discardReadyOfOtherEpochs(queue);
            // R-DLV-31: an attempt that finds no outcome slot stays ready; the entries behind it share no key with it, so they may pass
            for (Iterator<Entry> it = queue.ready.iterator(); claimed.size() < limit && it.hasNext();) {
                Entry entry = it.next();
                if (ledger != null && !ledger.holdSlot(entry.batch)) {
                    continue;
                }
                it.remove();
                claimed(queue, entry);
                claimed.add(entry.view());
            }
        }
        logDiscarded(target, discarded);
        return claimed;
    }

    /**
     * Discards the ready batches of a recording epoch other than the established one, such as one that was in delivery when the epoch ended and came back
     * (R-DLV-33); returns null when there was none.
     */
    private Purged discardReadyOfOtherEpochs(Queue queue) {
        if (!followsEpoch) {
            return null;
        }
        long count = 0;
        Long from = null;
        Long to = null;
        // ending one can make the next of its chains ready, which may be of an ended epoch too
        for (List<Entry> stale = staleReady(queue); !stale.isEmpty(); stale = staleReady(queue)) {
            for (Entry entry : stale) {
                end(queue, entry, End.ENDED_EPOCH);
                count++;
                from = from == null ? entry.seqId : Math.min(from, entry.seqId);
                to = to == null ? entry.seqId : Math.max(to, entry.seqId);
            }
        }
        return count == 0 ? null : new Purged(count, from, to);
    }

    private List<Entry> staleReady(Queue queue) {
        return queue.ready.stream().filter(entry -> !Objects.equals(entry.batch.recordingEpoch(), establishedEpoch)).toList();
    }

    private void logDiscarded(ClusterName target, Purged discarded) {
        if (discarded != null) {
            flush();
            LOG.infof("Discarded %d batches for cluster %s of a recording epoch that ended, seqId %d to %d; their sources cleared them when the epoch ended",
                    discarded.count(), target, discarded.fromSeqId(), discarded.toSeqId());
        }
    }

    @Override
    public Optional<QueuedBatch> claim(ClusterName target, long seqId) {
        Purged discarded;
        Optional<QueuedBatch> claimed = Optional.empty();
        synchronized (lock) {
            Queue queue = queues.get(target);
            promoteDue(queue, clock.instant());
            discarded = queue.spill.fault == null ? discardReadyOfOtherEpochs(queue) : null;
            Entry wanted = queue.open.get(seqId);
            if (wanted != null && queue.spill.fault == null && queue.ready.contains(wanted) && (ledger == null || ledger.holdSlot(wanted.batch))) {
                queue.ready.remove(wanted);
                claimed(queue, wanted);
                claimed = Optional.of(wanted.view());
            }
        }
        logDiscarded(target, discarded);
        return claimed;
    }

    @Override
    public void complete(long seqId, DeliveryOutcome outcome, String reason) {
        if (outcome != DeliveryOutcome.APPLIED && outcome != DeliveryOutcome.FAILED) {
            throw new IllegalArgumentException("Cannot complete with outcome " + outcome);
        }
        synchronized (lock) {
            Queue queue = queueOfClaimed(seqId);
            Entry entry = queue.open.get(seqId);
            end(queue, entry, outcome == DeliveryOutcome.APPLIED ? End.APPLIED : End.FAILED);
            if (outcome == DeliveryOutcome.FAILED) {
                queue.failedTotal++;
                queue.lastError = reason;
            }
        }
        flush();
    }

    @Override
    public void applied(long seqId, List<ApplyAnswer.Listing> listed) {
        synchronized (lock) {
            Queue queue = queueOfClaimed(seqId);
            end(queue, queue.open.get(seqId), End.APPLIED, listed, List.of());
        }
        flush();
    }

    @Override
    public void returned(long seqId, List<CrossingChange> changes) {
        synchronized (lock) {
            Queue queue = queueOfClaimed(seqId);
            end(queue, queue.open.get(seqId), End.RETURNED, List.of(), changes);
        }
        flush();
    }

    @Override
    public void returned(long seqId, MissingReference.Refusal refusal) {
        synchronized (lock) {
            Queue queue = queueOfClaimed(seqId);
            end(queue, queue.open.get(seqId), End.RETURNED, List.of(), List.of(), refusal);
        }
        flush();
    }

    private static Map<String, MissingReference> missingByObligation(SwitchyardBatch batch, MissingReference.Refusal refusal) {
        Integer index = refusal.item();
        if (index == null || index < 0 || index >= batch.items().size() || batch.items().get(index).obligationId() == null) {
            return Map.of();
        }
        return Map.of(batch.items().get(index).obligationId(), refusal.missing());
    }

    @Override
    public void release(long seqId, Duration backoff, String error) {
        Purged discarded = null;
        ClusterName target;
        synchronized (lock) {
            Queue queue = queueOfClaimed(seqId);
            target = queue.target;
            Entry entry = queue.open.get(seqId);
            entry.claimed = false;
            entry.failedAttempts++;
            queue.inFlightCount--;
            queue.inFlightBytes -= entry.size;
            queue.pendingCount++;
            queue.pendingBytes += entry.size;
            Instant now = clock.instant();
            entry.notBefore = now.plus(backoff);
            queue.backoff.add(entry);
            if (entry.countedUntil == null) {
                entry.countedUntil = now;
                queue.failing.add(entry);
                queue.failingBytes += entry.size;
            }
            queue.lastError = error;
            if (followsEpoch && !Objects.equals(entry.batch.recordingEpoch(), establishedEpoch)) {
                // it was in delivery when its epoch ended: it comes back only to be discarded, also while its target is not ready (R-DLV-33)
                end(queue, entry, End.ENDED_EPOCH);
                discarded = new Purged(1, seqId, seqId);
            }
        }
        logDiscarded(target, discarded);
    }

    @Override
    public List<FailedBatch> expire(ClusterName target, boolean ready, Duration maxRetryTime) {
        List<FailedBatch> expired = new ArrayList<>();
        synchronized (lock) {
            Queue queue = queues.get(target);
            Instant now = clock.instant();
            boolean counts = ready && queue.lastReady && queue.lastCheck != null;
            for (Entry entry : List.copyOf(queue.failing)) {
                if (counts) {
                    Instant from = entry.countedUntil.isAfter(queue.lastCheck) ? entry.countedUntil : queue.lastCheck;
                    if (now.isAfter(from)) {
                        entry.failedFor = entry.failedFor.plus(Duration.between(from, now));
                    }
                }
                entry.countedUntil = now;
                if (!entry.claimed && entry.failedFor.compareTo(maxRetryTime) > 0) {
                    end(queue, entry, End.EXPIRED);
                    String reason = "gave up after " + maxRetryTime + " of failing deliveries: " + queue.lastError;
                    queue.failedTotal++;
                    expired.add(FailedBatch.of(entry.seqId, entry.batch, reason, entry.context));
                }
            }
            queue.lastCheck = now;
            queue.lastReady = ready;
        }
        flush();
        return expired;
    }

    @Override
    public List<QueuedBatch> open(ClusterName target) {
        synchronized (lock) {
            return queues.get(target).open.values().stream().map(Entry::view).toList();
        }
    }

    @Override
    public Optional<CompletionStage<Void>> blocking(ClusterName target, Set<String> keys) {
        synchronized (lock) {
            Queue queue = queues.get(target);
            Entry latest = null;
            for (String key : keys) {
                TreeSet<Entry> chain = queue.chains.get(key);
                if (chain != null && (latest == null || chain.last().seqId > latest.seqId)) {
                    latest = chain.last();
                }
            }
            return Optional.ofNullable(latest).map(entry -> entry.ended);
        }
    }

    @Override
    public List<Context> blockingContexts(ClusterName target, Set<String> keys, int max) {
        synchronized (lock) {
            Queue queue = queues.get(target);
            Map<Long, Context> found = new TreeMap<>(Comparator.reverseOrder());
            for (String key : keys) {
                TreeSet<Entry> chain = queue.chains.get(key);
                if (chain == null) {
                    continue;
                }
                int taken = 0;
                for (Iterator<Entry> latest = chain.descendingIterator(); latest.hasNext() && taken < max; taken++) {
                    Entry entry = latest.next();
                    found.put(entry.seqId, entry.context);
                }
            }
            return found.values().stream().limit(max).toList();
        }
    }

    @Override
    public Purged purge(ClusterName target) {
        Purged purged = purgeLocked(target);
        flush();
        return purged;
    }

    private Purged purgeLocked(ClusterName target) {
        synchronized (lock) {
            Queue queue = queues.get(target);
            long count = 0;
            Long from = null;
            Long to = null;
            for (Entry entry : List.copyOf(queue.open.values())) {
                if (entry.claimed) {
                    continue;
                }
                end(queue, entry, End.PURGED);
                count++;
                from = from == null ? entry.seqId : from;
                to = entry.seqId;
            }
            Spill spill = queue.spill;
            Meta first = spill.spilledCount == 0 ? null : firstSpilled(spill);
            if (first != null) {
                count += spill.spilledCount;
                from = from == null ? first.seqId() : Math.min(from, first.seqId());
                to = to == null ? lastSpilledSeqId(spill) : Math.max(to, lastSpilledSeqId(spill));
            }
            clearSpilled(spill);
            spill.unread = 0;
            spill.handoffs.clear();
            if (spill.episode != null) {
                retire(spill);
            }
            if (ledger != null) {
                // purge is not supersession: the queue's groups get no outcome (R-DLV-30)
                ledger.abandon(target);
            }
            // R-PRX-37: only the purged queue gets a new incarnation, in the same step as its purge
            queueIds.put(target, UUID.randomUUID().toString());
            queue.refusing = false;
            queue.refusingSince = null;
            queue.lastRefusal = null;
            return new Purged(count, from, to);
        }
    }

    @Override
    public Map<ClusterName, Purged> followEpoch(String established) {
        Map<ClusterName, Purged> discarded = new EnumMap<>(ClusterName.class);
        synchronized (lock) {
            if (followsEpoch && Objects.equals(establishedEpoch, established)) {
                return discarded;
            }
            followsEpoch = true;
            establishedEpoch = established;
            if (ledger != null) {
                // their sources cleared these obligations when the epoch ended, so they get no outcome (R-TST-35)
                ledger.endEpochs(established);
            }
            for (Queue queue : queues.values()) {
                Purged purged = discardOtherEpochs(queue);
                if (purged.count() > 0) {
                    discarded.put(queue.target, purged);
                }
            }
        }
        flush();
        return discarded;
    }

    private Purged discardOtherEpochs(Queue queue) {
        long count = 0;
        Long from = null;
        Long to = null;
        for (Entry entry : List.copyOf(queue.open.values())) {
            if (entry.claimed || Objects.equals(entry.batch.recordingEpoch(), establishedEpoch)) {
                continue;
            }
            end(queue, entry, End.ENDED_EPOCH);
            count++;
            from = from == null ? entry.seqId : from;
            to = entry.seqId;
        }
        Spill spill = queue.spill;
        // a spill that also holds batches of the established epoch stays; its batches of other epochs are discarded as they come to be claimed
        if (spill.spilledCount > 0 && !spill.epochs.contains(establishedEpoch)) {
            Meta first = firstSpilled(spill);
            count += spill.spilledCount;
            if (first != null) {
                from = from == null ? first.seqId() : Math.min(from, first.seqId());
                to = to == null ? lastSpilledSeqId(spill) : Math.max(to, lastSpilledSeqId(spill));
            }
            clearSpilled(spill);
            spill.unread = 0;
            spill.handoffs.clear();
            if (spill.episode != null) {
                retire(spill);
            }
        }
        return new Purged(count, from, to);
    }

    /** Whether the calling thread holds the store's lock, for the test that no waiter runs under it (R-PRX-97). */
    boolean holdsLock() {
        return Thread.holdsLock(lock);
    }

    /** The running counts of the batches in memory (R-PRX-92). */
    record Counts(long pending, long inFlight, long failing, long pendingBytes, long inFlightBytes, long failingBytes) {
    }

    /** The records the writer wrote and the reader has not read back, for the test of the peek's race (D-279). */
    long unreadRecords(ClusterName target) {
        synchronized (lock) {
            return queues.get(target).spill.unread;
        }
    }

    Counts counts(ClusterName target) {
        synchronized (lock) {
            Queue queue = queues.get(target);
            return new Counts(queue.pendingCount, queue.inFlightCount, queue.failing.size(), queue.pendingBytes, queue.inFlightBytes, queue.failingBytes);
        }
    }

    @Override
    public TargetStats stats(ClusterName target) {
        synchronized (lock) {
            Queue queue = queues.get(target);
            Spill spill = queue.spill;
            Meta first = spill.spilledCount == 0 ? null : firstSpilled(spill);
            OptionalLong oldest = !queue.open.isEmpty() ? OptionalLong.of(queue.open.firstKey())
                    : first == null ? OptionalLong.empty() : OptionalLong.of(first.seqId());
            Optional<Instant> oldestAccepted = queue.open.isEmpty() ? Optional.empty() : Optional.of(queue.open.firstEntry().getValue().acceptedAt);
            if (oldestAccepted.isEmpty() && first != null) {
                oldestAccepted = Optional.of(first.acceptedAt());
            }
            return new TargetStats(queue.pendingCount + spill.spilledCount, queue.inFlightCount, queue.delivered, queue.failedTotal, queue.rejected,
                    countedBytes(queue), oldest, oldestAccepted,
                    queue.memoryBytes, spill.spilledBytes, spill.episode == null ? 0 : spill.episode.files().diskBytes(), spill.episode == null ? 0 : spill.episode.files().unreadBytes(), spill.spilledCount, spill.episode != null, spill.fault,
                    queue.lastError);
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
        } else if (spill.episode != null && spill.refilling && spill.unread > 0) {
            lock.notifyAll();
        }
    }

    /** R-PRX-105: whether the next record fits within the maximum once it is in memory while its segment still counts. */
    private boolean readBackFits(Queue queue, Spill spill) {
        Meta next = spill.spilledCount == 0 ? null : firstSpilled(spill);
        return next == null || countedBytes(queue) + next.size() <= spill.maxSize;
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
        if (spill.episode != null && spill.spilledCount == 0) {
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
                work.episode().files().append(work.seqId(), work.size(), work.acceptedAt(), payload);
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
                        spill.lastWrittenSeqId = work.seqId();
                        Meta stored = new Meta(work.seqId(), work.size(), work.acceptedAt());
                        if (spill.unread == 0) {
                            spill.head = stored;
                        } else if (spill.unread == 1) {
                            spill.next = stored;
                        }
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
        episodes.forEach(InMemoryEventStore::dispose);
    }

    /** R-PRX-79: frees the batch's accounting and counts it as failed, as a delivery that gives up is. */
    private FailedBatch writeFailed(Queue queue, Spill spill, BatchWork work, Exception cause) {
        spill.spilledCount--;
        spill.spilledBytes -= work.size();
        String reason = "the write to the spill failed: " + cause;
        FailedBatch failed = FailedBatch.of(work.seqId(), work.batch(), reason, SpillPayload.context(work.trace()));
        queue.failedTotal++;
        queue.lastError = reason;
        if (ledger != null) {
            ledger.spillWriteFailed(OutcomeLedger.refs(work.batch(), work.batch().items()));
        }
        endIfDrained(spill);
        return failed;
    }

    private void readLoop(ClusterName target, Queue queue) {
        Spill spill = queue.spill;
        while (true) {
            Episode episode;
            synchronized (lock) {
                try {
                    while (!closed && !(spill.fault == null && spill.episode != null && spill.refilling && spill.unread > 0 && readBackFits(queue, spill))) {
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
            Meta peeked = null;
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
                peeked = peekNext(episode);
            } catch (Exception e) {
                failure = e;
            }
            afterPeek.run();
            synchronized (lock) {
                if (closed) {
                    return;
                }
                if (spill.episode != episode) {
                    continue;
                }
                Meta read = spill.head;
                if (failure == null && (read == null || read.seqId() != record.seqId())) {
                    failure = new IllegalStateException("record " + record.seqId() + " is not the first batch of the spill");
                }
                // a record that was not completely written at the peek, and is by now, is the one the writer kept in next
                Meta following = peeked != null ? peeked : spill.next;
                if (failure == null && spill.unread > 1 && following == null) {
                    failure = new IllegalStateException("the record after " + record.seqId() + " cannot be found");
                }
                if (failure != null) {
                    fault(target, queue, failure);
                    continue;
                }
                spill.unread--;
                spill.spilledCount--;
                spill.spilledBytes -= read.size();
                if (spill.spilledCount == 0) {
                    spill.epochs.clear();
                }
                spill.head = following;
                spill.next = null;
                enter(queue, new Entry(record.seqId(), batch, read.size(), keys(batch), context, read.acceptedAt()));
                queue.memoryBytes += read.size();
                if (queue.memoryBytes >= spill.memorySize) {
                    spill.refilling = false;
                }
                endIfDrained(spill);
            }
            readBackListeners.forEach(listener -> listener.accept(target));
        }
    }

    /** The header of the record after the one just read, outside the lock; null when it is not completely written yet or cannot be read, as the next read finds out (D-279). */
    private static Meta peekNext(Episode episode) {
        try {
            return episode.reader().peek().map(header -> new Meta(header.seqId(), header.size(), header.acceptedAt())).orElse(null);
        } catch (SpillCorruptException e) {
            return null;
        }
    }

    /**
     * R-PRX-80: a record that cannot be read, decrypted or parsed latches a fault on the target's queue until the controller restarts: it delivers nothing, keeps
     * what it holds and still accepts batches within its maximum, so their sources keep their obligations and send them again once a restart replaces the queue.
     * Neither a purge nor a sleep clears the fault, and no queue incarnation changes because of it.
     */
    private void fault(ClusterName target, Queue queue, Exception cause) {
        Spill spill = queue.spill;
        spill.fault = new TargetStats.SpillFault(String.valueOf(cause), clock.instant(), spill.spilledCount);
        lock.notifyAll();
        LOG.errorf("The spill of cluster %s cannot be read (%s); delivery to %s stops with %d unread batches until the controller restarts. "
                + "Correct the cause, such as the disk of the spill directory, then restart the controller; the clusters send the unread batches again", target, cause, target,
                spill.spilledCount);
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
