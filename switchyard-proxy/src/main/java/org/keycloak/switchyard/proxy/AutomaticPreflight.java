// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.util.function.Consumer;

import io.vertx.core.Vertx;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;

/**
 * Runs the preflight check by itself each time a cluster turns ready (R-PRE-1), so the last result is current when the operator opens the status page.
 * The run blocks for up to about ten seconds, so it goes to a worker thread, never the event loop that reports the readiness.
 * One run at a time: turns ready during a run set one pending rerun, so none is lost and none piles up.
 * The controller role starts it before the capture monitor, whose first report may already turn a cluster ready.
 */
@Singleton
class AutomaticPreflight {

    private static final Logger LOG = Logger.getLogger(AutomaticPreflight.class);

    @Inject
    ReadinessMonitor readiness;
    @Inject
    Preflight preflight;
    @Inject
    Vertx vertx;

    private Runnable check;
    private Consumer<Runnable> executor;
    private boolean running;
    private boolean pending;
    private boolean closed;

    AutomaticPreflight() {
    }

    AutomaticPreflight(Runnable check, Consumer<Runnable> executor) {
        this.check = check;
        this.executor = executor;
    }

    void start() {
        if (check == null) {
            check = preflight::run;
            executor = work -> vertx.executeBlocking(() -> {
                work.run();
                return null;
            }, false);
        }
        readiness.onReady(this::turnedReady);
    }

    void close() {
        synchronized (this) {
            closed = true;
            pending = false;
        }
    }

    void turnedReady(ClusterName cluster) {
        synchronized (this) {
            if (closed) {
                return;
            }
            if (running) {
                pending = true;
                return;
            }
            running = true;
        }
        LOG.debugf("Cluster %s is ready, so the preflight check runs", cluster);
        try {
            executor.accept(this::runUntilIdle);
        } catch (RuntimeException e) {
            LOG.warnf("Cannot schedule the preflight check: %s", e.toString());
            synchronized (this) {
                running = false;
            }
        }
    }

    private void runUntilIdle() {
        do {
            try {
                check.run();
            } catch (RuntimeException e) {
                LOG.warnf("The automatic preflight check failed: %s", e.toString());
            }
        } while (again());
    }

    private synchronized boolean again() {
        if (closed || !pending) {
            running = false;
            return false;
        }
        pending = false;
        return true;
    }
}
