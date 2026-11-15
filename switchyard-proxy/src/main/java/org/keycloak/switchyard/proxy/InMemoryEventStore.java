// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.stream.Collectors;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.SwitchyardBatch;

/**
 * Single-instance {@link SwitchyardEventStore} with per-user and per-session scheduling (D-8, D-25).
 * All state changes happen under one lock, so scheduling decisions are consistent; the work under it is linear in the queue length.
 */
public final class InMemoryEventStore implements SwitchyardEventStore {

    private static final class Entry {
        final long seqId;
        final SwitchyardBatch batch;
        final long size;
        final Set<String> keys;
        boolean claimed;
        Instant notBefore = Instant.MIN;

        Entry(long seqId, SwitchyardBatch batch, long size) {
            this.seqId = seqId;
            this.batch = batch;
            this.size = size;
            this.keys = keys(batch);
        }

        boolean sharesKey(Set<String> others) {
            return keys.stream().anyMatch(others::contains);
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

        QueuedBatch view() {
            return new QueuedBatch(seqId, batch);
        }
    }

    private static final class Queue {
        final ConcurrentSkipListMap<Long, Entry> open = new ConcurrentSkipListMap<>();
        final ConcurrentSkipListMap<Long, FailedBatch> failed = new ConcurrentSkipListMap<>();
        long delivered;
        long openBytes;
        long rejected;
        String lastError;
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
    public OptionalLong store(SwitchyardBatch batch, long size, long maxBytes) {
        Objects.requireNonNull(batch);
        synchronized (lock) {
            Queue queue = queues.get(batch.sourceCluster().peer());
            if (queue.openBytes >= maxBytes) {
                queue.rejected++;
                return OptionalLong.empty();
            }
            long seqId = sequencer.next();
            queue.open.put(seqId, new Entry(seqId, batch, size));
            queue.openBytes += size;
            return OptionalLong.of(seqId);
        }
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
                        seqId, entry.batch.batchId(), entry.batch.realm(), entry.batch.sourceCluster(), reason));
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
            entry.notBefore = clock.instant().plus(backoff);
            queue.lastError = error;
        }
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
    public TargetStats stats(ClusterName target) {
        synchronized (lock) {
            Queue queue = queues.get(target);
            long inFlight = queue.open.values().stream().filter(e -> e.claimed).count();
            OptionalLong oldest = queue.open.isEmpty() ? OptionalLong.empty() : OptionalLong.of(queue.open.firstKey());
            return new TargetStats(queue.open.size() - inFlight, inFlight, queue.delivered, queue.failed.size(), queue.rejected,
                    oldest, queue.lastError);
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
