// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

import org.jboss.logging.Logger;
import org.keycloak.switchyard.spi.store.DispatchStore;
import org.switchyardforkeycloak.spi.store.Buckets;

/**
 * The dispatcher of one source node: it delivers recorded groups in the background on bounded parallel workers, so a commit only signals it
 * and never waits for a dispatch lock, a worker slot or a peer (D-362, R-SPI-104, R-SPI-118).
 * <p>
 * One dispatcher thread scans pages of due candidates, coalescing a commit's signal into one wake-up shortly after the first, refilling a
 * freed slot at once and scanning periodically for lost signals and restarts. It admits a candidate only while a slot is free and none of its
 * owners is busy on another worker, skipping busy ones so they cannot hide unrelated work; excess work stays in the database. Each worker runs
 * one attempt in transactions of its own; the database claim stays authoritative, and a refused or cancelled group is deferred rather than
 * waited for. Staged: nothing in production calls it yet (T-432).
 */
public final class DirectDelivery implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(DirectDelivery.class);

    /**
     * @param slots          the concurrent attempts of this node
     * @param pageSize       the candidates one database read returns
     * @param pages          the pages one scan reads at most while slots are free, before it backs off
     * @param wakeMillis     the delay from the first signal of an idle dispatcher to its scan; later signals never push it back
     * @param tickMillis     the period of the scan that recovers lost signals
     * @param deferMillis    how long a group whose claim was refused, or whose attempt failed before it resolved, stays out of scans
     * @param shutdownMillis how long closing waits for active attempts
     */
    public record Settings(int slots, int pageSize, int pages, long wakeMillis, long tickMillis, long deferMillis, long shutdownMillis) {

        public static Settings defaults() {
            return new Settings(4, 32, 4, 250, 1_000, 250, 5_000);
        }
    }

    /** Reads due candidates in a read transaction of its own, closed when it returns; empty while not recording. */
    public interface Candidates {
        List<DispatchStore.Candidate> page(int startBucket, int limit);
    }

    /** Runs one attempt of the common dispatch path for the group in Keycloak sessions and transactions of its own. */
    public interface Attempts {
        GroupDispatch.Result attempt(String groupId);
    }

    /** Runs tasks one at a time, on the dispatcher thread, after a delay. */
    public interface Timer {
        void schedule(Runnable task, long delayMillis);
    }

    private final Settings settings;
    private final Candidates candidates;
    private final Attempts attempts;
    private final LongSupplier clock;
    private final Timer timer;
    private final Executor workers;
    private final Runnable shutdown;
    private final AtomicBoolean signalled = new AtomicBoolean();
    private final AtomicBoolean refilling = new AtomicBoolean();
    private final AtomicBoolean backingOff = new AtomicBoolean();
    private final AtomicInteger attempted = new AtomicInteger();
    private final Object lock = new Object();
    // guarded by lock
    private final Set<String> busyGroups = new HashSet<>();
    private final Set<String> busyOwners = new HashSet<>();
    private final Map<String, Long> deferred = new HashMap<>();
    private int active;
    private int peak;
    private boolean open = true;
    private boolean closed;
    // the dispatcher thread's only
    private int cursor = ThreadLocalRandom.current().nextInt(Buckets.COUNT);

    DirectDelivery(Settings settings, Candidates candidates, Attempts attempts, LongSupplier clock, Timer timer, Executor workers, Runnable shutdown) {
        this.settings = settings;
        this.candidates = candidates;
        this.attempts = attempts;
        this.clock = clock;
        this.timer = timer;
        this.workers = workers;
        this.shutdown = shutdown;
        timer.schedule(this::tick, settings.tickMillis());
    }

    /** Starts a dispatcher with a thread of its own and {@code settings.slots()} workers named after {@code name}. */
    public static DirectDelivery start(Settings settings, Candidates candidates, Attempts attempts, String name) {
        ScheduledExecutorService dispatcher = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name(name).daemon().factory());
        ExecutorService pool = Executors.newFixedThreadPool(settings.slots(), Thread.ofPlatform().name(name + "-worker-", 1).daemon().factory());
        Timer timer = (task, delayMillis) -> {
            try {
                dispatcher.schedule(() -> {
                    try {
                        task.run();
                    } catch (RuntimeException e) {
                        LOG.errorf(e, "The direct delivery's scan failed; the next scan retries");
                    }
                }, delayMillis, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException e) {
                LOG.debugf("The direct delivery is shut down: %s", e.toString());
            }
        };
        return new DirectDelivery(settings, candidates, attempts, System::currentTimeMillis, timer, pool, () -> {
            dispatcher.shutdownNow();
            pool.shutdownNow();
        });
    }

    /** Called after a commit recorded direct work: schedules one scan if none is pending, and returns at once (R-SPI-118). */
    public void signal() {
        if (!signalled.getAndSet(true)) {
            timer.schedule(() -> {
                signalled.set(false);
                scan();
            }, settings.wakeMillis());
        }
    }

    /** The attempts running now. */
    public int active() {
        synchronized (lock) {
            return active;
        }
    }

    /** The most attempts that ran at once. */
    public int peak() {
        synchronized (lock) {
            return peak;
        }
    }

    /** The attempts started so far. */
    public int attempted() {
        return attempted.get();
    }

    /**
     * Closes admission for a handover and waits up to {@code timeoutMillis} for the active attempts; returns the groups still active, which
     * their fences protect until they resolve.
     */
    public Set<String> pause(long timeoutMillis) {
        synchronized (lock) {
            open = false;
            long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            long left;
            while (active > 0 && (left = end - System.nanoTime()) > 0) {
                try {
                    TimeUnit.NANOSECONDS.timedWait(lock, left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return new TreeSet<>(busyGroups);
        }
    }

    /** Opens admission again after a handover. */
    public void resume() {
        synchronized (lock) {
            if (closed) {
                return;
            }
            open = true;
        }
        timer.schedule(this::scan, 0);
    }

    /** Closes admission, waits for the active attempts and stops the threads; logs the attempts that are still active. */
    @Override
    public void close() {
        synchronized (lock) {
            closed = true;
        }
        Set<String> left = pause(settings.shutdownMillis());
        if (!left.isEmpty()) {
            LOG.warnf("Stopping the direct delivery with %d attempts still active on groups %s; their fences hold them until a later attempt",
                    left.size(), left);
        }
        shutdown.run();
    }

    private void tick() {
        synchronized (lock) {
            if (closed) {
                return;
            }
        }
        try {
            scan();
        } finally {
            timer.schedule(this::tick, settings.tickMillis());
        }
    }

    private void scan() {
        long now = clock.getAsLong();
        int free;
        synchronized (lock) {
            if (!open) {
                return;
            }
            deferred.values().removeIf(until -> until <= now);
            free = settings.slots() - active;
        }
        // a busy owner's work is scanned again when its worker frees the slot, a deferred group only after a back-off
        boolean deferredOnly = false;
        for (int p = 0; p < settings.pages() && free > 0; p++) {
            List<DispatchStore.Candidate> page;
            try {
                page = candidates.page(cursor, settings.pageSize());
            } catch (RuntimeException e) {
                LOG.warnf("Cannot read the due groups: %s; the next scan retries", e.toString());
                return;
            }
            for (DispatchStore.Candidate candidate : page) {
                if (free == 0) {
                    break;
                }
                // a busy owner's backlog cannot hide the buckets after it
                cursor = Math.floorMod(candidate.bucket() + 1, Buckets.COUNT);
                Admission admission = admit(candidate, now);
                if (admission == Admission.CLOSED) {
                    return;
                }
                if (admission == Admission.DEFERRED) {
                    deferredOnly = true;
                }
                if (admission != Admission.ADMITTED) {
                    continue;
                }
                if (submit(candidate)) {
                    free--;
                } else {
                    return;
                }
            }
            if (page.size() < settings.pageSize()) {
                break;
            }
        }
        if (deferredOnly && free > 0 && !backingOff.getAndSet(true)) {
            timer.schedule(() -> {
                backingOff.set(false);
                scan();
            }, settings.deferMillis());
        }
    }

    private enum Admission {
        ADMITTED,
        BUSY,
        DEFERRED,
        CLOSED
    }

    private Admission admit(DispatchStore.Candidate candidate, long now) {
        synchronized (lock) {
            if (!open || active >= settings.slots()) {
                return Admission.CLOSED;
            }
            if (busyGroups.contains(candidate.groupId()) || candidate.owners().stream().anyMatch(busyOwners::contains)) {
                return Admission.BUSY;
            }
            Long until = deferred.get(candidate.groupId());
            if (until != null && until > now) {
                return Admission.DEFERRED;
            }
            busyGroups.add(candidate.groupId());
            busyOwners.addAll(candidate.owners());
            active++;
            peak = Math.max(peak, active);
            return Admission.ADMITTED;
        }
    }

    private boolean submit(DispatchStore.Candidate candidate) {
        try {
            workers.execute(new Attempt(candidate));
            attempted.incrementAndGet();
            return true;
        } catch (RejectedExecutionException e) {
            LOG.warnf("Cannot start an attempt for group %s: %s", candidate.groupId(), e.toString());
            release(candidate, true);
            return false;
        }
    }

    /** A worker's task, naming its group for tests. */
    final class Attempt implements Runnable {
        final DispatchStore.Candidate candidate;

        private Attempt(DispatchStore.Candidate candidate) {
            this.candidate = candidate;
        }

        @Override
        public void run() {
            DirectDelivery.this.run(candidate);
        }
    }

    private void run(DispatchStore.Candidate candidate) {
        GroupDispatch.Result result = null;
        try {
            result = attempts.attempt(candidate.groupId());
        } catch (RuntimeException | Error e) {
            LOG.warnf("The attempt for group %s failed: %s; a later scan retries it", candidate.groupId(), e.toString());
        } finally {
            release(candidate, result == null || result.kind() == GroupDispatch.Kind.REFUSED || result.kind() == GroupDispatch.Kind.CANCELLED);
        }
    }

    private void release(DispatchStore.Candidate candidate, boolean defer) {
        boolean refill;
        synchronized (lock) {
            busyGroups.remove(candidate.groupId());
            busyOwners.removeAll(candidate.owners());
            active--;
            if (defer) {
                deferred.put(candidate.groupId(), clock.getAsLong() + settings.deferMillis());
            }
            lock.notifyAll();
            refill = open;
        }
        if (refill && !refilling.getAndSet(true)) {
            timer.schedule(() -> {
                refilling.set(false);
                scan();
            }, 0);
        }
    }
}
