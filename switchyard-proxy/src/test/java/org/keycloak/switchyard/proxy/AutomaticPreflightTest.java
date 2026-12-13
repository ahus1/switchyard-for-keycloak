// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;

class AutomaticPreflightTest {

    private final Queue<Runnable> queued = new ArrayDeque<>();
    private final AtomicInteger runs = new AtomicInteger();
    private Runnable body = runs::incrementAndGet;
    private final AutomaticPreflight automatic = new AutomaticPreflight(() -> body.run(), queued::add);

    private void drain() {
        while (!queued.isEmpty()) {
            queued.poll().run();
        }
    }

    @Test
    void schedulesOnlyOnTransitionsToReadyAndNeverRunsInTheCaller() {
        var readiness = new ReadinessMonitor();
        readiness.onReady(automatic::turnedReady);
        readiness.update(ClusterName.BLUE, true);
        assertEquals(0, runs.get());
        drain();
        assertEquals(1, runs.get());
        readiness.update(ClusterName.BLUE, true);
        assertTrue(queued.isEmpty());
        readiness.update(ClusterName.BLUE, false);
        readiness.update(ClusterName.BLUE, true);
        drain();
        assertEquals(2, runs.get());
    }

    @Test
    void transitionsDuringARunCoalesceIntoOneTrailingRun() {
        body = () -> {
            if (runs.incrementAndGet() == 1) {
                automatic.turnedReady(ClusterName.BLUE);
                automatic.turnedReady(ClusterName.GREEN);
            }
        };
        automatic.turnedReady(ClusterName.BLUE);
        automatic.turnedReady(ClusterName.GREEN);
        assertEquals(1, queued.size());
        drain();
        assertEquals(2, runs.get());
        automatic.turnedReady(ClusterName.BLUE);
        drain();
        assertEquals(3, runs.get());
    }

    @Test
    void aFailedRunReleasesTheScheduler() {
        body = () -> {
            runs.incrementAndGet();
            throw new IllegalStateException("boom");
        };
        automatic.turnedReady(ClusterName.BLUE);
        drain();
        automatic.turnedReady(ClusterName.BLUE);
        drain();
        assertEquals(2, runs.get());
    }

    @Test
    void aRejectedSubmissionReleasesTheScheduler() {
        var rejecting = new AutomaticPreflight(runs::incrementAndGet, work -> {
            throw new IllegalStateException("closed");
        });
        rejecting.turnedReady(ClusterName.BLUE);
        rejecting.turnedReady(ClusterName.BLUE);
        assertEquals(0, runs.get());
    }

    @Test
    void closeStopsQueuedPendingAndNewWork() {
        body = () -> {
            runs.incrementAndGet();
            automatic.turnedReady(ClusterName.GREEN);
            automatic.close();
        };
        automatic.turnedReady(ClusterName.BLUE);
        drain();
        assertEquals(1, runs.get());
        automatic.turnedReady(ClusterName.BLUE);
        assertTrue(queued.isEmpty());
    }
}
