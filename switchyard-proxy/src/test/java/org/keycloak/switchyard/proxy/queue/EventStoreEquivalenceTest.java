// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.itemBatch;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.sync;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletionStage;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.GrantRevoke;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.common.SingleUseRemove;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserLogout;
import org.keycloak.switchyard.common.UserSessions;
import org.keycloak.switchyard.proxy.common.QueuedBatch;
import org.keycloak.switchyard.proxy.ingestion.InMemorySequencer;
import org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.TestClock;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore.Limits;

/**
 * R-TST-9, D-261: the same seeded random sequence of ingests, logouts, claims, completions, failed attempts, expiries and purges runs on
 * {@link InMemoryEventStoreReference}, the store before 019, and on {@link InMemoryEventStore}; after each step both return the same values
 * and show the same open queues, stats and failed batches.
 * <p>
 * The places where a difference is accepted, and the only ones:
 * <ol>
 * <li>The {@code batchId} of an echo is drawn at random by each store, so {@link #withoutId} blanks it in what is compared.
 * <li>R-PRX-90 and R-PRX-94: a batch that loses its last item to a logout stays queued and empty in the reference and is delivered, and the store ends it
 * at once; {@link #endEmptied} ends exactly those batches in the reference too,
 * right after the ingest that emptied them and without counting them as delivered, so nothing else is left out of the comparison.
 * A batch that arrives empty after the drops of R-PRX-25 is not queued by either (R-PRX-84), and neither takes a seqId for it.
 * <li>D-263: {@code fresh} (R-MET-11) is true when the ready set holds a batch or a batch is in backoff, and the reference also counts a batch that
 * waits behind one in delivery through another key, so it marks fewer batches fresh; {@link #fresh} accepts exactly a reference's {@code false}
 * against the store's {@code true}, and nothing else.
 * </ol>
 * The default run takes {@value #DEFAULT_SEQUENCES} sequences; {@code -Dswitchyard.equivalence.sequences=N} runs more, as the extended runs do.
 */
class EventStoreEquivalenceTest {

    static final int DEFAULT_SEQUENCES = 60;
    static final int STEPS = 400;

    static final String[] USERS = {"u0", "u1", "u2", "u3", "u4"};
    static final String[] SESSIONS = {"s0", "s1", "s2", "s3", "s4", "s5", "s6", "s7"};
    static final String[] KEYS = {"k0", "k1", "k2", "k3"};

    record Claimed(long seqId, SwitchyardBatch batch, java.time.Instant acceptedAt, boolean fresh, boolean draining) {
    }

    /** The queued batches as they are compared; the one place that leaves out what the accepted differences of the list above allow. */
    static List<Claimed> acceptedDifferences(List<QueuedBatch> batches) {
        return batches.stream().map(q -> new Claimed(q.seqId(), withoutId(q.batch()), q.acceptedAt(), q.fresh(), q.draining())).toList();
    }

    /** The store's batches as they are compared with the reference's: the same, with {@code fresh} lowered where D-263 accepts the difference. */
    static List<Claimed> acceptedDifferences(List<QueuedBatch> reference, List<QueuedBatch> store) {
        List<Claimed> compared = acceptedDifferences(store);
        if (reference.size() != store.size()) {
            return compared;
        }
        List<Claimed> result = new ArrayList<>();
        for (int i = 0; i < compared.size(); i++) {
            Claimed c = compared.get(i);
            boolean fresh = reference.get(i).seqId() == c.seqId() ? fresh(reference.get(i), c.fresh()) : c.fresh();
            result.add(new Claimed(c.seqId(), c.batch(), c.acceptedAt(), fresh, c.draining()));
        }
        return result;
    }

    static SwitchyardBatch withoutId(SwitchyardBatch b) {
        return new SwitchyardBatch(b.schemaVersion(), null, b.sourceCluster(), b.sourceVersion(), b.keyId(), b.realm(), b.createdAt(), b.userIds(), b.sessionIds(),
                b.singleUseKeys(), b.items(), b.resync(), b.unguarded(), b.recordingEpoch(), b.attemptId());
    }

    static List<FailedBatch> withoutId(List<FailedBatch> failed) {
        return failed.stream().map(f -> new FailedBatch(f.seqId(), null, f.realm(), f.sourceCluster(), f.reason(), f.entries(), null)).toList();
    }

    static boolean fresh(QueuedBatch reference, boolean store) {
        return store && reference.fresh();
    }

    TestClock clock;
    InMemoryEventStoreReference reference;
    InMemoryEventStore store;
    Random random;
    /** The batches this test claimed and has not completed or released: the store lists none, and a purge, a logout or a sleep may have removed them since. */
    final Map<ClusterName, Set<Long>> claimedIds = new EnumMap<>(ClusterName.class);

    Set<Long> claimedOpen(ClusterName target) {
        Set<Long> ids = new TreeSet<>(claimedIds.computeIfAbsent(target, t -> new TreeSet<>()));
        ids.retainAll(reference.open(target).stream().map(QueuedBatch::seqId).collect(Collectors.toSet()));
        return ids;
    }

    Set<Long> pendingOpen(ClusterName target) {
        Set<Long> ids = reference.open(target).stream().map(QueuedBatch::seqId).collect(Collectors.toCollection(TreeSet::new));
        ids.removeAll(claimedIds.computeIfAbsent(target, t -> new TreeSet<>()));
        return ids;
    }

    @Test
    void bothStoresDoTheSame() {
        int sequences = Integer.getInteger("switchyard.equivalence.sequences", DEFAULT_SEQUENCES);
        for (long seed = 1; seed <= sequences; seed++) {
            runSequence(seed);
        }
    }

    /** R-STA-25, D-284: every claimed batch fails, and no purge or clearing intervenes, so both lists reach their bound and evict the same batches. */
    @Test
    void bothStoresBoundTheFailedBatchesTheSame() {
        random = new Random(1);
        clock = new TestClock();
        holds.clear();
        claimedIds.clear();
        reference = new InMemoryEventStoreReference(new InMemorySequencer(), clock);
        store = new InMemoryEventStore(new InMemorySequencer(), clock);
        for (int round = 0; round < 80; round++) {
            for (int i = 0; i < 20; i++) {
                ingest("round " + round + " ingest " + i);
            }
            for (ClusterName target : ClusterName.values()) {
                List<QueuedBatch> expected = reference.claimNext(target, 50);
                assertEquals(acceptedDifferences(expected), acceptedDifferences(expected, store.claimNext(target, 50)), "round " + round + " claimNext");
                for (QueuedBatch queued : expected) {
                    reference.complete(queued.seqId(), DeliveryOutcome.FAILED, "reason");
                    store.complete(queued.seqId(), DeliveryOutcome.FAILED, "reason");
                }
            }
            compare("round " + round);
        }
        for (ClusterName target : ClusterName.values()) {
            assertEquals(InMemoryEventStore.MAX_FAILED, store.failed(target).size(), "failed list " + target);
            assertTrue(store.stats(target).failedOmitted() > 0, "omitted " + target);
        }
    }

    void runSequence(long seed) {
        random = new Random(seed);
        clock = new TestClock();
        holds.clear();
        claimedIds.clear();
        reference = new InMemoryEventStoreReference(new InMemorySequencer(), clock);
        store = new InMemoryEventStore(new InMemorySequencer(), clock);
        for (int step = 0; step < STEPS; step++) {
            step("seed " + seed + " step " + step);
        }
    }

    void step(String where) {
        ClusterName target = random.nextBoolean() ? ClusterName.BLUE : ClusterName.GREEN;
        int op = random.nextInt(100);
        String what = where + " op " + op;
        if (op < 40) {
            ingest(what);
        } else if (op < 55) {
            int limit = 1 + random.nextInt(4);
            List<QueuedBatch> expected = reference.claimNext(target, limit);
            assertEquals(acceptedDifferences(expected), acceptedDifferences(expected, store.claimNext(target, limit)), what + " claimNext");
            expected.forEach(q -> claimedIds.computeIfAbsent(target, t -> new TreeSet<>()).add(q.seqId()));
        } else if (op < 60) {
            Long seqId = pick(pendingOpen(target));
            if (seqId != null) {
                Optional<QueuedBatch> expected = reference.claim(target, seqId);
                Optional<QueuedBatch> actual = store.claim(target, seqId);
                expected.ifPresent(q -> claimedIds.computeIfAbsent(target, t -> new TreeSet<>()).add(q.seqId()));
                assertEquals(claimed(expected), actual.isPresent() && expected.isPresent()
                        ? Optional.of(acceptedDifferences(List.of(expected.get()), List.of(actual.get())).get(0)) : claimed(actual), what + " claim");
            }
        } else if (op < 72) {
            Long seqId = pick(claimedOpen(target));
            if (seqId != null) {
                DeliveryOutcome outcome = random.nextInt(4) == 0 ? DeliveryOutcome.FAILED : DeliveryOutcome.APPLIED;
                reference.complete(seqId, outcome, "reason");
                store.complete(seqId, outcome, "reason");
                claimedIds.get(target).remove(seqId);
            }
        } else if (op < 82) {
            Long seqId = pick(claimedOpen(target));
            if (seqId != null) {
                Duration backoff = Duration.ofSeconds(random.nextInt(20));
                reference.release(seqId, backoff, "error");
                store.release(seqId, backoff, "error");
                claimedIds.get(target).remove(seqId);
            }
        } else if (op < 90) {
            boolean ready = random.nextInt(3) != 0;
            Duration max = Duration.ofSeconds(5 + random.nextInt(60));
            assertEquals(withoutId(reference.expire(target, ready, max)), withoutId(store.expire(target, ready, max)), what + " expire");
        } else if (op < 92) {
            assertEquals(reference.purge(target), store.purge(target), what + " purge");
        } else if (op < 94) {
            assertEquals(reference.clearFailed(target), store.clearFailed(target), what + " clearFailed");
        } else {
            Duration advance = Duration.ofSeconds(random.nextInt(30));
            clock.advance(advance);
        }
        compare(what);
    }

    void ingest(String what) {
        ClusterName source = random.nextBoolean() ? ClusterName.BLUE : ClusterName.GREEN;
        SwitchyardBatch batch = randomBatch(source);
        long size = 1 + random.nextInt(50);
        Limits limits = Limits.inMemory(random.nextInt(10) == 0 ? 200 : Long.MAX_VALUE);
        boolean draining = random.nextBoolean();
        assertEquals(reference.store(batch, size, limits, draining), store.store(batch, size, limits, draining), what + " store");
        endEmptied();
    }

    /** The accepted difference of R-PRX-94: removes from the reference the queued batches that the logout emptied, which the store no longer holds. */
    @SuppressWarnings("unchecked")
    void endEmptied() {
        try {
            Field queuesField = InMemoryEventStoreReference.class.getDeclaredField("queues");
            queuesField.setAccessible(true);
            Field lockField = InMemoryEventStoreReference.class.getDeclaredField("lock");
            lockField.setAccessible(true);
            for (ClusterName target : ClusterName.values()) {
                Set<Long> kept = new TreeSet<>();
                store.open(target).forEach(q -> kept.add(q.seqId()));
                for (QueuedBatch queued : reference.open(target)) {
                    if (!queued.batch().items().isEmpty() || kept.contains(queued.seqId())) {
                        continue;
                    }
                    Object queue = queuesField.get(reference) instanceof Map<?, ?> m ? m.get(target) : null;
                    Field openField = queue.getClass().getDeclaredField("open");
                    openField.setAccessible(true);
                    Object entry = ((Map<Long, Object>) openField.get(queue)).remove(queued.seqId());
                    Field sizeField = entry.getClass().getDeclaredField("size");
                    sizeField.setAccessible(true);
                    Method freed = InMemoryEventStoreReference.class.getDeclaredMethod("freed", queue.getClass(), long.class);
                    freed.setAccessible(true);
                    synchronized (lockField.get(reference)) {
                        freed.invoke(reference, queue, sizeField.getLong(entry));
                    }
                }
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    SwitchyardBatch randomBatch(ClusterName source) {
        List<SwitchyardPayload> payloads = new ArrayList<>();
        int count = 1 + random.nextInt(3);
        for (int i = 0; i < count; i++) {
            String user = USERS[random.nextInt(USERS.length)];
            String session = SESSIONS[random.nextInt(SESSIONS.length)];
            payloads.add(switch (random.nextInt(13)) {
                case 0, 1, 2 -> random.nextBoolean() ? sync(session, user, random.nextBoolean()) : sync(session, user, random.nextBoolean(), "client", "other");
                case 3 -> new UserSessions(user, List.of(session), List.of());
                case 11 -> random.nextBoolean() ? InMemoryEventStoreTest.upsert(user) : InMemoryEventStoreTest.federatedUpsert(user);
                case 4, 5 -> new SessionLogout(session, user, random.nextBoolean() ? null : random.nextBoolean());
                case 6 -> new UserLogout(user);
                case 7 -> new UserDelete(user);
                case 8 -> new GrantRevoke(user, random.nextBoolean() ? "client" : "other", null);
                case 9 -> new SingleUsePut(KEYS[random.nextInt(KEYS.length)], null, null);
                default -> new SingleUseRemove(KEYS[random.nextInt(KEYS.length)]);
            });
        }
        SwitchyardBatch batch = itemBatch(source, payloads.toArray(SwitchyardPayload[]::new));
        if (random.nextInt(4) == 0) {
            List<String> keys = List.of(KEYS[random.nextInt(KEYS.length)]);
            return new SwitchyardBatch(batch.schemaVersion(), batch.batchId(), batch.sourceCluster(), batch.sourceVersion(), batch.keyId(), batch.realm(),
                    batch.createdAt(), batch.userIds(), batch.sessionIds(), keys, batch.items(), batch.resync(), batch.unguarded(), batch.recordingEpoch(), batch.attemptId());
        }
        return batch;
    }

    Long pick(Set<Long> ids) {
        if (ids.isEmpty()) {
            return null;
        }
        return new ArrayList<>(new TreeSet<>(ids)).get(random.nextInt(ids.size()));
    }

    static Optional<Claimed> claimed(Optional<QueuedBatch> batch) {
        return batch.map(q -> acceptedDifferences(List.of(q)).get(0));
    }

    void compare(String what) {
        for (ClusterName target : ClusterName.values()) {
            List<QueuedBatch> expected = reference.open(target);
            assertEquals(acceptedDifferences(expected), acceptedDifferences(expected, store.open(target)), what + " open " + target);
            assertEquals(withoutId(reference.failed(target)), withoutId(store.failed(target)), what + " failed " + target);
            assertEquals(reference.stats(target), store.stats(target), what + " stats " + target);
            Set<String> keys = new TreeSet<>();
            for (int i = 0; i < 3; i++) {
                keys.add(random.nextBoolean() ? "u:" + USERS[random.nextInt(USERS.length)] : random.nextBoolean() ? "s:" + SESSIONS[random.nextInt(SESSIONS.length)]
                        : random.nextInt(5) == 0 ? "r:realm" : "k:" + KEYS[random.nextInt(KEYS.length)]);
            }
            Optional<CompletionStage<Void>> blocking = store.blocking(target, keys);
            assertEquals(reference.blocking(target, keys).isPresent(), blocking.isPresent(), what + " blocking " + target + " " + keys);
            blocking.ifPresent(stage -> {
                long latest = store.open(target).stream().filter(q -> holdKeys(q.batch()).stream().anyMatch(keys::contains)).mapToLong(QueuedBatch::seqId).max().orElseThrow();
                holds.add(new Hold(target, keys, stage, latest));
            });
        }
        releases(what);
    }

    record Hold(ClusterName target, Set<String> keys, CompletionStage<Void> stage, long latest) {
    }

    final List<Hold> holds = new ArrayList<>();

    /** A hold's stage is complete exactly when the latest batch that held its keys, when the hold began, has left the queue. */
    void releases(String what) {
        holds.removeIf(hold -> {
            boolean ended = reference.open(hold.target()).stream().noneMatch(q -> q.seqId() == hold.latest());
            assertEquals(ended, hold.stage().toCompletableFuture().isDone(), what + " release of " + hold.target() + " " + hold.keys() + " at " + hold.latest());
            return ended;
        });
    }

    /** The keys as the proxy builds them: {@code u:}, {@code s:} and {@code k:} prefixes, and {@code r:<realm>} for a batch with single-use keys. */
    static Set<String> holdKeys(SwitchyardBatch batch) {
        Set<String> keys = new TreeSet<>();
        batch.userIds().forEach(id -> keys.add("u:" + id));
        if (batch.sessionIds() != null) {
            batch.sessionIds().forEach(id -> keys.add("s:" + id));
        }
        if (batch.singleUseKeys() != null && !batch.singleUseKeys().isEmpty()) {
            batch.singleUseKeys().forEach(hash -> keys.add("k:" + hash));
            keys.add("r:" + batch.realm());
        }
        return keys;
    }
}
