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
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CloneEvidence;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.spi.SwitchyardConfig;

/**
 * Whether this node may send to the other cluster on the direct route: only while its last check of the other cluster succeeded and found it a
 * clone of the same epoch and marker (R-SPI-126, R-CAP-27, D-393). A send that gets no answer counts the other cluster as not ready, and checks
 * follow with the backoff of {@code R-SPI-80} until one succeeds.
 */
public final class PeerReadiness implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(PeerReadiness.class);

    /** Runs a check later; production uses a daemon thread of its own. */
    interface Scheduler {
        void schedule(Runnable task, long delayMillis);
    }

    private final ClusterName self;
    private final Supplier<CaptureRecord> view;
    private final Supplier<PeerProbe.Result> probe;
    private final LongSupplier clock;
    private final Scheduler scheduler;
    private final ScheduledExecutorService executor;
    private final List<Runnable> readyListeners = new CopyOnWriteArrayList<>();
    private boolean reachable;
    private boolean eligible;
    private long readySince = -1;
    // since when checks retry after a send without an answer, or -1
    private long failingSince = -1;
    private boolean checkScheduled;
    private boolean closed;
    private long outages;

    PeerReadiness(SwitchyardConfig config, Supplier<CaptureRecord> view) {
        this(config.cluster(), view, new PeerProbe(config)::probe, Time::currentTimeMillis, Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "switchyard-peer-check");
            thread.setDaemon(true);
            return thread;
        }));
    }

    private PeerReadiness(ClusterName self, Supplier<CaptureRecord> view, Supplier<PeerProbe.Result> probe, LongSupplier clock,
            ScheduledExecutorService executor) {
        this(self, view, probe, clock, (task, delay) -> executor.schedule(task, delay, TimeUnit.MILLISECONDS), executor);
    }

    PeerReadiness(ClusterName self, Supplier<CaptureRecord> view, Supplier<PeerProbe.Result> probe, LongSupplier clock, Scheduler scheduler) {
        this(self, view, probe, clock, scheduler, null);
    }

    private PeerReadiness(ClusterName self, Supplier<CaptureRecord> view, Supplier<PeerProbe.Result> probe, LongSupplier clock, Scheduler scheduler,
            ScheduledExecutorService executor) {
        this.self = self;
        this.view = view;
        this.probe = probe;
        this.clock = clock;
        this.scheduler = scheduler;
        this.executor = executor;
    }

    /** Whether the last check succeeded and found the other cluster eligible, and no send got no answer since. */
    public synchronized boolean ready() {
        return reachable && eligible;
    }

    /** Since when the other cluster has been ready without a break, or {@code -1} while it is not (R-SPI-81). */
    public synchronized long readySince() {
        return ready() ? readySince : -1;
    }

    /** Whether the last check or send reached the other cluster's extension. */
    synchronized boolean reachable() {
        return reachable;
    }

    /** How often a check or send found the other cluster unreachable. */
    synchronized long outages() {
        return outages;
    }

    /** Runs {@code listener} each time the other cluster becomes ready, outside this object's lock. */
    void onReady(Runnable listener) {
        readyListeners.add(listener);
    }

    /** Checks the other cluster's stored decision now and records the result. */
    PeerProbe.Result check() {
        PeerProbe.Result result = probe.get();
        probed(result.reachable(), result.record());
        return result;
    }

    /** Records a check: whether it reached the other cluster and the decision that cluster stores. */
    void probed(boolean reached, CaptureRecord peer) {
        boolean becameReady;
        boolean retry;
        synchronized (this) {
            boolean wasReady = ready();
            transition(reached);
            eligible = reached && CloneEvidence.peerEligible(view.get(), peer);
            becameReady = !wasReady && ready();
            if (becameReady) {
                readySince = clock.getAsLong();
            }
            if (reached) {
                failingSince = -1;
            }
            retry = !reached && failingSince >= 0;
        }
        if (retry) {
            scheduleCheck();
        }
        if (becameReady) {
            readyListeners.forEach(Runnable::run);
        }
    }

    /** A send got no answer of the other cluster's extension: not ready until a check succeeds. */
    void unanswered() {
        synchronized (this) {
            transition(false);
            if (failingSince < 0) {
                failingSince = clock.getAsLong();
            }
        }
        scheduleCheck();
    }

    private void transition(boolean reached) {
        ClusterName peer = self.peer();
        if (reached != reachable) {
            if (reached) {
                LOG.infof("Cluster %s answers the extension on %s", peer, self);
            } else {
                LOG.warnf("Cluster %s does not answer the extension on %s; checks will retry, and recorded changes wait for it", peer, self);
            }
        }
        if (!reached) {
            outages++;
            readySince = -1;
        }
        reachable = reached;
    }

    private void scheduleCheck() {
        long delay;
        synchronized (this) {
            if (checkScheduled || closed) {
                return;
            }
            checkScheduled = true;
            delay = GroupDispatch.backoff(clock.getAsLong() - failingSince);
        }
        scheduler.schedule(() -> {
            synchronized (this) {
                checkScheduled = false;
                if (closed) {
                    return;
                }
            }
            try {
                check();
            } catch (RuntimeException e) {
                LOG.debugf("The check of cluster %s failed: %s", self.peer(), e.toString());
                probed(false, null);
            }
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
