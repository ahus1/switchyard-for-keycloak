// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.itemBatch;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.sync;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.proxy.common.QueuedBatch;
import org.keycloak.switchyard.proxy.ingestion.InMemorySequencer;
import org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.TestClock;

/**
 * R-TST-10, D-262: the cost per call of each operation on a queue of 30,000 batches is at most {@value #RATIO} times its cost on 3,000, plus a small
 * floor for calls too short to measure; a scan that grows with the queue fails, the noise of a machine does not.
 * {@code -Dswitchyard.scaling.store=reference} runs it on {@link InMemoryEventStoreReference}, which must fail.
 */
class EventStoreScalingTest {

    static final int SMALL = 3_000;
    static final int LARGE = 30_000;
    static final int CALLS = 200;
    static final int ROUNDS = 3;
    static final double RATIO = 5;
    static final double FLOOR_NANOS = 2_000;

    static final ClusterName TARGET = ClusterName.BLUE;
    static final List<SwitchyardBatch> QUEUED = new ArrayList<>();
    static final List<SwitchyardBatch> LOGOUTS = new ArrayList<>();

    static {
        for (int i = 0; i < LARGE + CALLS; i++) {
            QUEUED.add(itemBatch(ClusterName.GREEN, sync("s" + i, "u" + i, false)));
        }
        for (int i = 0; i < CALLS; i++) {
            LOGOUTS.add(itemBatch(ClusterName.BLUE, new SessionLogout("s" + (SMALL / 2 + i), "u" + (SMALL / 2 + i), null)));
        }
    }

    static SwitchyardEventStore newStore() {
        TestClock clock = new TestClock();
        return "reference".equals(System.getProperty("switchyard.scaling.store"))
                ? new InMemoryEventStoreReference(new InMemorySequencer(), clock)
                : new InMemoryEventStore(new InMemorySequencer(), clock);
    }

    /** Nanoseconds per call of each operation on a queue of {@code size} batches. */
    static Map<String, Double> measure(int size) {
        SwitchyardEventStore store = newStore();
        long[] seqIds = new long[size];
        for (int i = 0; i < size; i++) {
            seqIds[i] = store.store(QUEUED.get(i));
        }
        Map<String, Double> costs = new LinkedHashMap<>();
        costs.put("ingest", time(CALLS, i -> store.store(QUEUED.get(size + i))));
        costs.put("logout", time(CALLS, i -> store.store(LOGOUTS.get(i))));
        costs.put("blocking", time(CALLS, i -> assertTrue(store.blocking(TARGET, Set.of("u:u" + (size - 1 - i), "s:s" + (size - 1 - i))).isPresent())));
        costs.put("stats", time(CALLS, i -> store.stats(TARGET)));
        costs.put("claimNext", time(CALLS, i -> assertEquals(1, store.claimNext(TARGET, 1).size())));
        costs.put("claim", time(CALLS, i -> assertTrue(store.claim(TARGET, seqIds[size - 1 - i]).isPresent())));
        costs.put("complete", time(CALLS, i -> store.complete(seqIds[i], DeliveryOutcome.APPLIED, "applied")));
        return costs;
    }

    interface Call {
        void run(int i);
    }

    static double time(int calls, Call call) {
        long start = System.nanoTime();
        for (int i = 0; i < calls; i++) {
            call.run(i);
        }
        return (double) (System.nanoTime() - start) / calls;
    }

    static Map<String, Double> best(int size) {
        Map<String, Double> best = new LinkedHashMap<>();
        for (int round = 0; round < ROUNDS; round++) {
            measure(size).forEach((operation, nanos) -> best.merge(operation, nanos, Math::min));
        }
        return best;
    }

    @Test
    void costPerCallDoesNotGrowWithTheQueue() {
        measure(SMALL);
        Map<String, Double> small = best(SMALL);
        Map<String, Double> large = best(LARGE);
        List<String> failures = new ArrayList<>();
        small.forEach((operation, nanos) -> {
            double ratio = large.get(operation) / nanos;
            System.out.printf("scaling %-9s %,10.0f ns at %d, %,10.0f ns at %d, ratio %.2f%n", operation, nanos, SMALL, large.get(operation), LARGE, ratio);
            if (large.get(operation) > RATIO * nanos + FLOOR_NANOS) {
                failures.add(operation + " " + ratio);
            }
        });
        assertTrue(failures.isEmpty(), "the cost per call grew with the queue beyond " + RATIO + ": " + failures);
    }

    @Test
    void threadsMixingOperationsOnBothTargetsFinish() throws Exception {
        runThreads(SMALL);
        for (int size : new int[] {SMALL, LARGE}) {
            long nanos = runThreads(size);
            long calls = 4L * THREAD_ROUNDS * 5;
            System.out.printf("threads %d batches: %,d calls in %d ms, %,.0f calls/s%n", size, calls, TimeUnit.NANOSECONDS.toMillis(nanos),
                    calls * 1e9 / nanos);
        }
    }

    static final int THREAD_ROUNDS = 2_000;

    static long runThreads(int size) throws Exception {
        SwitchyardEventStore store = newStore();
        for (int i = 0; i < size; i++) {
            store.store(QUEUED.get(i));
            store.store(itemBatch(ClusterName.BLUE, sync("b" + i, "bu" + i, false)));
        }
        AtomicInteger ids = new AtomicInteger();
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try {
            long start = System.nanoTime();
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < 4; t++) {
                int thread = t;
                futures.add(executor.submit(() -> {
                    for (int i = 0; i < THREAD_ROUNDS; i++) {
                        ClusterName target = (i + thread) % 2 == 0 ? ClusterName.BLUE : ClusterName.GREEN;
                        ClusterName source = target == ClusterName.BLUE ? ClusterName.GREEN : ClusterName.BLUE;
                        int id = ids.incrementAndGet();
                        store.store(itemBatch(source, sync("t" + id, "tu" + id, false)));
                        for (QueuedBatch claimed : store.claimNext(target, 1)) {
                            store.complete(claimed.seqId(), DeliveryOutcome.APPLIED, "applied");
                        }
                        store.blocking(target, Set.of("u:tu" + id, "s:t" + id));
                        store.stats(target);
                    }
                }));
            }
            for (Future<?> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
            return System.nanoTime() - start;
        } finally {
            executor.shutdownNow();
        }
    }
}
