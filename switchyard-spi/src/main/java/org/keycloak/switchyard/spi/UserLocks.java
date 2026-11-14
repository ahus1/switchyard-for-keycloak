// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.jboss.logging.Logger;

/**
 * JVM-local locks per user ID that keep snapshot order and {@code seqId} order the same on one node (D-6, R-SPI-13 … R-SPI-15).
 * <p>
 * Locks are single-permit semaphores, so a lock taken while preparing a batch can be released by the thread that runs the
 * after-completion step.
 */
public final class UserLocks {

    static final int DEFAULT_STRIPES = 1024;

    private static final Logger LOG = Logger.getLogger(UserLocks.class);

    private final Semaphore[] stripes;
    private final AtomicLong timeouts = new AtomicLong();

    public UserLocks() {
        this(DEFAULT_STRIPES);
    }

    UserLocks(int count) {
        if (Integer.bitCount(count) != 1) {
            throw new IllegalArgumentException("stripe count must be a power of two: " + count);
        }
        stripes = new Semaphore[count];
        for (int i = 0; i < count; i++) {
            stripes[i] = new Semaphore(1);
        }
    }

    /**
     * Takes the locks of the given users in stripe order. After the timeout, it proceeds with the locks it already holds.
     */
    public Held acquire(Collection<String> userIds, Duration timeout) {
        TreeSet<Integer> indices = new TreeSet<>();
        for (String userId : userIds) {
            indices.add(stripe(userId));
        }
        long deadline = System.nanoTime() + timeout.toNanos();
        List<Semaphore> held = new ArrayList<>(indices.size());
        for (int index : indices) {
            Semaphore semaphore = stripes[index];
            boolean acquired;
            try {
                acquired = semaphore.tryAcquire(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                acquired = false;
            }
            if (!acquired) {
                long count = timeouts.incrementAndGet();
                LOG.warnf("Waited longer than %d ms for the lock of users %s; capturing without it (lock timeouts: %d)",
                        timeout.toMillis(), userIds, count);
                return new Held(held, true);
            }
            held.add(semaphore);
        }
        return new Held(held, false);
    }

    public long timeouts() {
        return timeouts.get();
    }

    private int stripe(String userId) {
        int h = userId.hashCode();
        return (h ^ (h >>> 16)) & (stripes.length - 1);
    }

    /** The locks one batch holds; {@link #release()} may run on any thread and only once has an effect. */
    public static final class Held {

        private final List<Semaphore> semaphores;
        private final boolean timedOut;
        private final AtomicBoolean released = new AtomicBoolean();

        private Held(List<Semaphore> semaphores, boolean timedOut) {
            this.semaphores = semaphores;
            this.timedOut = timedOut;
        }

        public boolean timedOut() {
            return timedOut;
        }

        public void release() {
            if (released.compareAndSet(false, true)) {
                semaphores.forEach(Semaphore::release);
            }
        }
    }
}
