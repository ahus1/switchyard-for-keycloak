// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import jakarta.enterprise.context.ApplicationScoped;

/**
 * The controller's signal that it is shutting down and the registry of the proxy polls it holds (feature 038, R-PRX-145).
 * Registering a poll and starting the shutdown exclude each other under one lock, so a poll that races the start is either woken or told that the shutdown has begun, and never waits for its normal timeout.
 * A wake-up only schedules the poll's own completion, so the thread that starts the shutdown never blocks on a request.
 */
@ApplicationScoped
public class ControllerShutdown {

    /** A pending poll's way back to its Vert.x context. */
    interface Waiter {
        /** Called at most once, from any thread, without blocking. */
        void wake();
    }

    private final Object lock = new Object();
    private final Set<Waiter> waiters = new LinkedHashSet<>();
    private volatile boolean stopping;

    /** Whether the shutdown has begun; it never turns back. */
    boolean stopping() {
        return stopping;
    }

    /** Registers a pending poll, unless the shutdown has begun, in which case the caller answers at once. */
    boolean register(Waiter waiter) {
        synchronized (lock) {
            if (stopping) {
                return false;
            }
            waiters.add(waiter);
            return true;
        }
    }

    void unregister(Waiter waiter) {
        synchronized (lock) {
            waiters.remove(waiter);
        }
    }

    /** The number of polls that wait for the shutdown or their normal end. */
    int pending() {
        synchronized (lock) {
            return waiters.size();
        }
    }

    /** Marks the shutdown and wakes every pending poll once; a second call does nothing. */
    void begin() {
        List<Waiter> woken;
        synchronized (lock) {
            if (stopping) {
                return;
            }
            stopping = true;
            woken = new ArrayList<>(waiters);
            waiters.clear();
        }
        for (Waiter waiter : woken) {
            try {
                waiter.wake();
            } catch (RuntimeException e) {
                // the other polls still need their wake-up; a poll that cannot be woken ends at its own timeout or disconnect
            }
        }
    }
}
