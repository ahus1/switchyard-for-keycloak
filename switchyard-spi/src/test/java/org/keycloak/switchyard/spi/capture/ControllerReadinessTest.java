// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.Admission;

/** A node sends batches through the controller only while its last check found the queue accepting, and releases only while the peer is ready (R-SPI-128). */
class ControllerReadinessTest {

    private static final Admission OPEN = new Admission(true, true);
    private static final Admission FULL = new Admission(false, true);

    private final AtomicLong clock = new AtomicLong(1_000_000);
    private final AtomicReference<Admission> answer = new AtomicReference<>();
    private final List<Long> delays = new ArrayList<>();
    private final List<Runnable> scheduled = new ArrayList<>();
    private final AtomicInteger probes = new AtomicInteger();
    private final AtomicInteger opened = new AtomicInteger();
    private ControllerReadiness gate;

    @BeforeEach
    void start() {
        gate = new ControllerReadiness(() -> {
            probes.incrementAndGet();
            return answer.get();
        }, clock::get, (task, delay) -> {
            delays.add(delay);
            scheduled.add(task);
        });
        gate.onReady(opened::incrementAndGet);
    }

    @Test
    void theGateStartsClosedAndASenderAsksForOneCheckAtOnce() {
        assertFalse(gate.accepting());
        assertFalse(gate.peerReady());

        gate.demand();
        gate.demand();

        assertEquals(List.of(0L), delays);
        answer.set(OPEN);
        runScheduled();
        assertTrue(gate.accepting());
        assertTrue(gate.peerReady());
        assertEquals(clock.get(), gate.readySince());
        assertEquals(1, opened.get());
        assertTrue(scheduled.isEmpty(), "an open gate with a ready peer checks no more");
    }

    @Test
    void aFullQueueClosesTheGateAndChecksFollowOneAtATimeWithTheBackoffUntilOneFindsRoom() {
        open();
        answer.set(FULL);

        gate.refused();
        gate.refused();
        gate.demand();

        assertFalse(gate.accepting());
        assertEquals(-1, gate.readySince());
        assertTrue(gate.peerReady(), "releases still go while the queue refuses");
        assertEquals(List.of(100L), delays, "one check per node, after the first backoff");

        clock.addAndGet(100);
        runScheduled();
        clock.addAndGet(400);
        runScheduled();
        clock.addAndGet(120_000);
        runScheduled();
        assertEquals(List.of(100L, 100L, 500L, 60_000L), delays, "the backoff doubles with the time refused, up to a minute");
        assertEquals(4, probes.get());
        assertEquals(1, opened.get());

        answer.set(OPEN);
        runScheduled();
        assertTrue(gate.accepting());
        assertEquals(2, opened.get());
        assertTrue(scheduled.isEmpty());
    }

    @Test
    void aCallSayingTheQueueAcceptsChecksAtOnceAndReplacesTheCheckDueLater() {
        open();
        answer.set(FULL);
        gate.refused();
        clock.addAndGet(100);
        runScheduled();
        clock.addAndGet(30_000);
        runScheduled();
        assertEquals(30_100L, delays.get(delays.size() - 1));
        Runnable later = scheduled.remove(0);

        answer.set(OPEN);
        gate.checkNow();
        assertEquals(0L, delays.get(delays.size() - 1));
        runScheduled();
        assertTrue(gate.accepting());
        int before = probes.get();
        later.run();
        assertEquals(before, probes.get(), "the replaced check does nothing");
    }

    @Test
    void aCallOnAnOpenGateChecksNothing() {
        open();
        gate.checkNow();
        assertTrue(scheduled.isEmpty());
    }

    @Test
    void releasesWaitWhileThePeerIsNotReadyAndChecksContinueUntilItIs() {
        answer.set(new Admission(true, false));
        gate.demand();
        runScheduled();

        assertTrue(gate.accepting());
        assertFalse(gate.peerReady());
        assertEquals(List.of(0L, 100L), delays);

        answer.set(OPEN);
        clock.addAndGet(100);
        runScheduled();
        assertTrue(gate.peerReady());
        assertTrue(scheduled.isEmpty());
    }

    @Test
    void noAnswerToACheckKeepsTheGateClosed() {
        gate.demand();
        runScheduled();

        assertFalse(gate.accepting());
        assertFalse(gate.peerReady());
        assertEquals(1, scheduled.size());
        assertEquals(0, opened.get());
    }

    @Test
    void aClosedGateStopsItsChecks() {
        gate.close();
        gate.demand();
        assertTrue(scheduled.isEmpty());
    }

    private void open() {
        answer.set(OPEN);
        gate.demand();
        runScheduled();
        delays.clear();
        assertTrue(gate.accepting());
    }

    private void runScheduled() {
        Runnable task = scheduled.remove(0);
        task.run();
    }
}
