// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.jboss.logging.Logger;
import org.keycloak.common.util.Time;
import org.keycloak.switchyard.common.Admission;
import org.keycloak.switchyard.spi.SwitchyardConfig;

/**
 * Whether this node may send to the controller on the proxy route: batches only while its last check found the controller's queue for the
 * other cluster accepting them, releases only while it found the other cluster ready (R-SPI-128, D-398). A refusal for a full queue or a send
 * without an answer closes the gate, and checks follow, one at a time, with the backoff of {@code R-SPI-80} until one finds the queue accepting;
 * only a check opens it.
 */
public final class ControllerReadiness implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(ControllerReadiness.class);

    /** Runs a check later; production uses a daemon thread of its own. */
    interface Scheduler {
        void schedule(Runnable task, long delayMillis);
    }

    private final Supplier<Admission> probe;
    private final LongSupplier clock;
    private final Scheduler scheduler;
    private final ScheduledExecutorService executor;
    private final List<Runnable> readyListeners = new CopyOnWriteArrayList<>();
    private boolean accepting;
    private boolean peerReady;
    private long readySince = -1;
    // since when the gate has not been fully open, which paces the checks, or -1
    private long failingSince = -1;
    // the scheduled check that may run; an earlier one that a check at once replaced does nothing
    private long scheduledToken;
    private boolean checkScheduled;
    private boolean closed;

    ControllerReadiness(SwitchyardConfig config) {
        this(new ControllerProbe(config)::probe, Time::currentTimeMillis, Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "switchyard-controller-check");
            thread.setDaemon(true);
            return thread;
        }));
    }

    private ControllerReadiness(Supplier<Admission> probe, LongSupplier clock, ScheduledExecutorService executor) {
        this(probe, clock, (task, delay) -> executor.schedule(task, delay, TimeUnit.MILLISECONDS), executor);
    }

    ControllerReadiness(Supplier<Admission> probe, LongSupplier clock, Scheduler scheduler) {
        this(probe, clock, scheduler, null);
    }

    private ControllerReadiness(Supplier<Admission> probe, LongSupplier clock, Scheduler scheduler, ScheduledExecutorService executor) {
        this.probe = probe;
        this.clock = clock;
        this.scheduler = scheduler;
        this.executor = executor;
    }

    /** Whether the last check found the queue accepting batches, and no refusal or send without an answer came since. */
    public synchronized boolean accepting() {
        return accepting;
    }

    /** Whether the last check found the other cluster ready, which lets releases go whether or not the queue accepts. */
    public synchronized boolean peerReady() {
        return peerReady;
    }

    /** Since when the queue has accepted batches without a break, or {@code -1} while it does not (R-SPI-81). */
    public synchronized long readySince() {
        return accepting ? readySince : -1;
    }

    /** Runs {@code listener} each time a check finds the queue accepting after it did not, outside this object's lock. */
    void onReady(Runnable listener) {
        readyListeners.add(listener);
    }

    /** Checks the controller now and records the result. */
    void check() {
        Admission admission;
        try {
            admission = probe.get();
        } catch (RuntimeException e) {
            LOG.debugf("The check of the controller failed: %s", e.toString());
            admission = null;
        }
        checked(admission);
    }

    /** Records a check's answer, {@code null} when the controller gave none. */
    void checked(Admission admission) {
        boolean opened;
        boolean again;
        synchronized (this) {
            boolean wasAccepting = accepting;
            accepting = admission != null && admission.accepting();
            peerReady = admission != null && admission.peerReady();
            opened = !wasAccepting && accepting;
            if (opened) {
                readySince = clock.getAsLong();
                LOG.debugf("The controller's queue accepts batches again");
            }
            again = !(accepting && peerReady);
            if (!again) {
                failingSince = -1;
            } else if (failingSince < 0) {
                failingSince = clock.getAsLong();
            }
        }
        if (again) {
            scheduleCheck(false);
        }
        if (opened) {
            readyListeners.forEach(Runnable::run);
        }
    }

    /** The controller refused a batch as its queue is full, or a send got no answer from it: closed until a check finds the queue accepting. */
    void refused() {
        synchronized (this) {
            if (accepting) {
                LOG.debugf("The controller's queue does not accept batches; the outbox keeps them until a check finds room");
            }
            accepting = false;
            readySince = -1;
            if (failingSince < 0) {
                failingSince = clock.getAsLong();
            }
        }
        scheduleCheck(false);
    }

    /** A sender found the gate closed: checks the controller now if no check is due, as after a start. */
    void demand() {
        scheduleCheck(false);
    }

    /** A call of outcomes says that the queue accepts batches again: checks now instead of at the end of the backoff (R-WIRE-21). */
    public void checkNow() {
        synchronized (this) {
            if (accepting && peerReady) {
                return;
            }
        }
        scheduleCheck(true);
    }

    private void scheduleCheck(boolean now) {
        long token;
        long delay;
        synchronized (this) {
            if (closed || checkScheduled && !now) {
                return;
            }
            checkScheduled = true;
            token = ++scheduledToken;
            delay = now || failingSince < 0 ? 0 : GroupDispatch.backoff(clock.getAsLong() - failingSince);
        }
        scheduler.schedule(() -> {
            synchronized (this) {
                if (closed || token != scheduledToken) {
                    return;
                }
                checkScheduled = false;
            }
            check();
        }, delay);
    }

    @Override
    public void close() {
        synchronized (this) {
            closed = true;
        }
        if (executor != null) {
            executor.shutdownNow();
        }
    }
}
