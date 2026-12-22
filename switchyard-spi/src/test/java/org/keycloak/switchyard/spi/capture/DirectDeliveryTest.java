// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.spi.store.DispatchStore;
import org.switchyardforkeycloak.spi.store.Buckets;

/** The scheduling of {@link DirectDelivery} on a virtual clock, a manual timer and manual workers (T-419, R-SPI-118, R-TST-49). */
class DirectDeliveryTest {

    private static final DirectDelivery.Settings SETTINGS = new DirectDelivery.Settings(4, 8, 4, 250, 1_000, 250, 5_000);

    private final AtomicLong clock = new AtomicLong(1_000_000);
    private final ManualTimer timer = new ManualTimer();
    private final ManualWorkers workers = new ManualWorkers();
    private final Map<String, DispatchStore.Candidate> due = new ConcurrentHashMap<>();
    private final List<String> attempts = new ArrayList<>();

    @Test
    void signalsCoalesceIntoOneWakeShortlyAfterTheFirstThatLaterSignalsNeverPushBack() {
        DirectDelivery delivery = delivery(this::deliver);
        add("g1", "u1");
        delivery.signal();
        clock.addAndGet(200);
        delivery.signal();
        delivery.signal();
        assertEquals(List.of(1_000L, 250L), timer.delays());
        timer.advance(50);
        assertEquals(List.of(), attempts, "not before the wake");
        timer.advance(200);
        assertEquals(1, workers.size(), "the wake 250 ms after the first signal admits the group");
        delivery.signal();
        assertEquals(1, timer.pending(250), "a signal after the wake schedules the next one");
    }

    @Test
    void aLostSignalIsRecoveredByThePeriodicScan() {
        delivery(this::deliver);
        add("g1", "u1");
        timer.advance(999);
        assertEquals(0, workers.size());
        timer.advance(1);
        assertEquals(1, workers.size(), "the tick finds work whose signal was lost");
        workers.runAll();
        assertEquals(List.of("g1"), attempts);
    }

    @Test
    void saturationStaysBoundedAndExcessWorkStaysInTheDatabase() {
        DirectDelivery delivery = delivery(this::deliver);
        for (int i = 0; i < 10; i++) {
            add("g" + i, "u" + i);
        }
        delivery.signal();
        timer.advance(250);
        assertEquals(4, workers.size(), "one task per free slot, none queued behind busy workers");
        assertEquals(4, delivery.active());
        timer.advance(10_000);
        assertEquals(4, workers.size(), "periodic scans admit nothing while every slot is busy");
        assertEquals(4, delivery.peak());
    }

    @Test
    void aFreedSlotRefillsAtOnceWhileTheHeldAttemptStillRuns() {
        DirectDelivery delivery = delivery(this::deliver);
        for (int i = 0; i < 6; i++) {
            add("g" + i, "u" + i);
        }
        delivery.signal();
        timer.advance(250);
        // the scan starts at a random bucket, so the held group is whichever came first
        String held = workers.queued().getFirst();
        workers.run(1);
        timer.advance(0);
        assertEquals(4, delivery.active(), "the freed slot refills without another wake delay");
        assertEquals(4, workers.size(), "the held attempt and three others");
        assertTrue(workers.queued().contains(held), "the first attempt is still held");
    }

    @Test
    void aBusyOwnersBacklogDoesNotHideUnrelatedWork() {
        DirectDelivery delivery = delivery(this::deliver);
        for (int i = 0; i < 12; i++) {
            add("hot" + String.format("%02d", i), "hot-user", (short) 0);
        }
        add("cold", "cold-user", (short) 1);
        delivery.signal();
        timer.advance(250);
        assertEquals(Set.of("hot00", "cold"), Set.copyOf(workers.queued()), "one attempt per owner, the next pages reached past the backlog");
        assertEquals(2, delivery.active());
    }

    @Test
    void aRefusedGroupIsDeferredInsteadOfRetriedHot() {
        DirectDelivery delivery = delivery(group -> {
            attempts.add(group);
            return new GroupDispatch.Result(GroupDispatch.Kind.REFUSED, DispatchStore.Refusal.BLOCKED, null, List.of(group), "BLOCKED");
        });
        add("g1", "u1");
        delivery.signal();
        timer.advance(250);
        workers.runAll();
        timer.advance(0);
        assertEquals(0, workers.size(), "the refill scan skips the refused group");
        timer.advance(249);
        assertEquals(0, workers.size());
        timer.advance(1);
        assertEquals(1, workers.size(), "the back-off scans it again");
        assertEquals(List.of("g1"), attempts);
    }

    @Test
    void aFailedAttemptReleasesItsSlotAndOwners() {
        DirectDelivery delivery = delivery(group -> {
            throw new IllegalStateException("crash");
        });
        // one bucket, so the scan's random start cannot reorder them
        add("g1", "u1", (short) 0);
        add("g2", "u1", (short) 0);
        delivery.signal();
        timer.advance(250);
        assertEquals(List.of("g1"), workers.queued());
        workers.runAll();
        timer.advance(0);
        assertEquals(0, delivery.active() - workers.size());
        assertEquals(List.of("g2"), workers.queued(), "the owner is free again, the failed group deferred");
    }

    @Test
    void aHeldPeerNeitherBlocksTheSignallingRequestNorShutdownWhichAccountsForEveryWorker() throws Exception {
        CountDownLatch peer = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(2);
        Map<String, DispatchStore.Candidate> store = new ConcurrentHashMap<>();
        for (int i = 0; i < 3; i++) {
            store.put("g" + i, new DispatchStore.Candidate("g" + i, (short) i, Set.of("u" + i)));
        }
        DirectDelivery delivery = DirectDelivery.start(new DirectDelivery.Settings(2, 8, 1, 10, 1_000, 50, 200),
                (start, limit) -> List.copyOf(new TreeMap<>(store).values()), group -> {
                    started.countDown();
                    try {
                        peer.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    store.remove(group);
                    return new GroupDispatch.Result(GroupDispatch.Kind.DELIVERED, null, "a", List.of(group), null);
                }, "direct-delivery-test");
        try {
            delivery.signal();
            assertTrue(started.await(5, TimeUnit.SECONDS));
            long before = System.nanoTime();
            for (int i = 0; i < 1_000; i++) {
                delivery.signal();
            }
            assertTrue(Duration.ofNanos(System.nanoTime() - before).toMillis() < 1_000, "a signal never waits for a worker or the peer");
            assertEquals(2, delivery.active(), "both slots held, the third group waits in the store");
            assertEquals(Set.of("g0", "g1"), delivery.pause(100), "a handover sees every active attempt");
            peer.countDown();
            assertEquals(Set.of(), delivery.pause(5_000));
            assertEquals(Map.of("g2", store.get("g2")), store, "nothing admitted while paused");
            delivery.resume();
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!store.isEmpty() && System.nanoTime() < end) {
                Thread.sleep(10);
            }
            assertEquals(Map.of(), store);
        } finally {
            delivery.close();
        }
        assertEquals(0, delivery.active());
    }

    @Test
    void shutdownWithEverySlotBusyReturnsAfterItsBoundAndNamesTheActiveAttempts() throws Exception {
        CountDownLatch started = new CountDownLatch(2);
        DirectDelivery delivery = DirectDelivery.start(new DirectDelivery.Settings(2, 8, 1, 10, 1_000, 50, 100),
                (start, limit) -> List.of(new DispatchStore.Candidate("g0", (short) 0, Set.of("u0")),
                        new DispatchStore.Candidate("g1", (short) 1, Set.of("u1"))),
                group -> {
                    started.countDown();
                    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                    while (System.nanoTime() < end) {
                        Thread.onSpinWait();
                    }
                    return new GroupDispatch.Result(GroupDispatch.Kind.DELIVERED, null, "a", List.of(group), null);
                }, "direct-delivery-shutdown-test");
        delivery.signal();
        assertTrue(started.await(5, TimeUnit.SECONDS));
        long before = System.nanoTime();
        delivery.close();
        long took = Duration.ofNanos(System.nanoTime() - before).toMillis();
        assertTrue(took >= 100 && took < 900, "closing waits its bound, not for the attempts: " + took);
        delivery.signal();
        assertEquals(2, delivery.attempted(), "nothing admitted after closing");
    }

    private DirectDelivery delivery(Function<String, GroupDispatch.Result> attempt) {
        return new DirectDelivery(SETTINGS, this::page, attempt::apply, clock::get, timer, workers, () -> {
        });
    }

    private GroupDispatch.Result deliver(String group) {
        attempts.add(group);
        due.remove(group);
        return new GroupDispatch.Result(GroupDispatch.Kind.DELIVERED, null, "attempt", List.of(group), null);
    }

    private void add(String group, String owner) {
        add(group, owner, (short) Math.floorMod(group.hashCode(), Buckets.COUNT));
    }

    private void add(String group, String owner, short bucket) {
        due.put(group, new DispatchStore.Candidate(group, bucket, Set.of(owner)));
    }

    // as DispatchStore.due: from the start bucket, wrapping, in group order within a bucket
    private List<DispatchStore.Candidate> page(int start, int limit) {
        return due.values().stream()
                .sorted(Comparator.comparingInt((DispatchStore.Candidate c) -> Math.floorMod(c.bucket() - start, Buckets.COUNT))
                        .thenComparing(DispatchStore.Candidate::groupId))
                .limit(limit)
                .toList();
    }

    private final class ManualTimer implements DirectDelivery.Timer {
        private record Task(long at, long delay, long order, Runnable task) {
        }

        private final List<Task> tasks = new ArrayList<>();
        private long order;

        @Override
        public void schedule(Runnable task, long delayMillis) {
            tasks.add(new Task(clock.get() + delayMillis, delayMillis, order++, task));
        }

        List<Long> delays() {
            return tasks.stream().map(Task::delay).toList();
        }

        long pending(long delay) {
            return tasks.stream().filter(t -> t.delay() == delay).count();
        }

        void advance(long millis) {
            long end = clock.get() + millis;
            while (true) {
                Task next = tasks.stream().filter(t -> t.at() <= end).min(Comparator.comparingLong(Task::at).thenComparingLong(Task::order)).orElse(null);
                if (next == null) {
                    break;
                }
                tasks.remove(next);
                clock.set(Math.max(clock.get(), next.at()));
                next.task().run();
            }
            clock.set(end);
        }
    }

    private static final class ManualWorkers implements Executor {
        private record Work(String group, Runnable task) {
        }

        private final List<Work> queue = new ArrayList<>();

        @Override
        public void execute(Runnable command) {
            queue.add(new Work(((DirectDelivery.Attempt) command).candidate.groupId(), command));
        }

        int size() {
            return queue.size();
        }

        void run(int index) {
            queue.remove(index).task().run();
        }

        void runAll() {
            while (!queue.isEmpty()) {
                run(0);
            }
        }

        List<String> queued() {
            return queue.stream().map(Work::group).toList();
        }
    }
}
