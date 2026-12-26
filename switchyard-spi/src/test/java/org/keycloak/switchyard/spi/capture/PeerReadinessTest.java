// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.spec.SecretKeySpec;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.WireHeaders;
import org.keycloak.switchyard.spi.SwitchyardConfig;

/** A node sends to the other cluster on the direct route only while its last check of it succeeded (R-SPI-126, R-CAP-27, D-393). */
class PeerReadinessTest {

    private static final CaptureRecord SELF = record("marker-1");
    private static final CaptureRecord COPY_BEFORE_THE_MARKER = record(null);

    private final AtomicLong clock = new AtomicLong(1_000_000);
    private final AtomicReference<PeerProbe.Result> answer = new AtomicReference<>(unreachable());
    private final List<Long> delays = new ArrayList<>();
    private final List<Runnable> scheduled = new ArrayList<>();
    private final AtomicInteger probes = new AtomicInteger();
    private final AtomicInteger becameReady = new AtomicInteger();
    private PeerReadiness readiness;

    private HttpServer peer;
    private final AtomicInteger applies = new AtomicInteger();
    private volatile long peerDelayMillis;

    @BeforeEach
    void start() throws IOException {
        readiness = new PeerReadiness(ClusterName.BLUE, () -> SELF, () -> {
            probes.incrementAndGet();
            return answer.get();
        }, clock::get, (task, delay) -> {
            delays.add(delay);
            scheduled.add(task);
        });
        readiness.onReady(becameReady::incrementAndGet);
        peer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        peer.createContext("/", exchange -> {
            applies.incrementAndGet();
            try {
                Thread.sleep(peerDelayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.getResponseHeaders().add(WireHeaders.SWITCHYARD_VERSION, "test");
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        peer.setExecutor(Executors.newCachedThreadPool());
        peer.start();
    }

    @AfterEach
    void stop() {
        peer.stop(0);
    }

    @Test
    void notReadyUntilACheckFindsTheCloneOfTheSameEpochAndMarker() {
        assertFalse(readiness.ready(), "no check yet");
        assertEquals(-1, readiness.readySince());

        readiness.probed(true, COPY_BEFORE_THE_MARKER);
        assertTrue(readiness.reachable(), "the check still reports what it reached");
        assertFalse(readiness.ready(), "a copy before the marker is not the clone");

        clock.addAndGet(20);
        readiness.probed(true, SELF);
        assertTrue(readiness.ready());
        assertEquals(clock.get(), readiness.readySince(), "ready since the check that found the clone");
        assertEquals(1, becameReady.get());

        clock.addAndGet(20);
        readiness.probed(true, SELF);
        assertEquals(clock.get() - 20, readiness.readySince(), "a further check keeps the time");
        assertEquals(1, becameReady.get(), "only a change to ready wakes the relay");
        assertTrue(delays.isEmpty(), "checks that reach the other cluster schedule nothing");
    }

    @Test
    void aSendWithoutAnAnswerChecksAgainWithBackoffAndResumesOnlyAfterACheckSucceeds() {
        readiness.probed(true, SELF);
        readiness.unanswered();
        readiness.unanswered();

        assertFalse(readiness.ready(), "a send without an answer ends the readiness");
        assertEquals(List.of(100L), delays, "one check at a time, after the first backoff");

        long failingSince = clock.get();
        for (long elapsed : List.of(100L, 400L, 5_000L, 90_000L)) {
            clock.set(failingSince + elapsed);
            runScheduled();
            assertFalse(readiness.ready(), "a failing check does not resume sending");
        }
        assertEquals(List.of(100L, 100L, 400L, 5_000L, 60_000L), delays, "the backoff grows with the failing time, up to one minute");

        answer.set(new PeerProbe.Result(true, clock.get(), SELF));
        runScheduled();

        assertTrue(readiness.ready(), "a successful check resumes sending");
        assertEquals(2, becameReady.get(), "the relay wakes for what waited");
        assertTrue(scheduled.isEmpty(), "no further check is scheduled");
        assertEquals(5, delays.size());
        assertEquals(5, probes.get());
    }

    @Test
    void theDispatcherSendsNothingToTheOtherClusterWhileItsCheckFails() {
        Dispatcher dispatcher = dispatcher();
        try {
            assertEquals(-1, send(dispatcher).status());
            assertFalse(send(dispatcher).sent(), "no check yet: nothing left the node");
            assertEquals(0, applies.get());

            dispatcher.peer().probed(true, SELF);
            assertEquals(204, send(dispatcher).status());
            assertEquals(1, applies.get());

            peerDelayMillis = 500;
            assertEquals(-1, send(dispatcher).status(), "no answer within the timeout");
            assertEquals(2, applies.get());
            assertFalse(dispatcher.peer().ready());
            assertFalse(send(dispatcher).sent(), "the next batch waits for a check");
            assertEquals(2, applies.get());

            peerDelayMillis = 0;
            dispatcher.peer().probed(true, SELF);
            assertEquals(204, send(dispatcher).status(), "sends resume after a successful check");
            assertEquals(3, applies.get());
        } finally {
            dispatcher.close();
        }
    }

    private void runScheduled() {
        List<Runnable> due = new ArrayList<>(scheduled);
        scheduled.clear();
        due.forEach(Runnable::run);
    }

    private Dispatcher dispatcher() {
        Dispatcher dispatcher = new Dispatcher(new SwitchyardConfig(ClusterName.BLUE, URI.create("http://127.0.0.1:1"), "secret", Duration.ofMillis(200),
                SwitchyardConfig.DEFAULT_RESYNC_MAX_ENTRIES, SwitchyardConfig.DEFAULT_CAPTURE_REFRESH_INTERVAL, new SecretKeySpec(new byte[32], "AES"),
                SwitchyardConfig.DEFAULT_OUTBOX_SEND_TIMEOUT, SwitchyardConfig.DEFAULT_OUTBOX_MAX_RETRY_TIME,
                URI.create("http://127.0.0.1:" + peer.getAddress().getPort()), SwitchyardConfig.DEFAULT_DIRECT_APPLY_WINDOW));
        dispatcher.capture().update(SELF);
        return dispatcher;
    }

    private static GroupDispatch.Answer send(Dispatcher dispatcher) {
        SwitchyardBatch batch = new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "key", "realm", 1L,
                List.of(), null, null, List.of(), null, "epoch-1", UUID.randomUUID());
        return dispatcher.attempt(GroupDispatch.Origin.LIVE, CaptureRoute.DIRECT, batch, System.currentTimeMillis() + 5_000, 200, null);
    }

    private static CaptureRecord record(String marker) {
        return new CaptureRecord(CaptureState.RECORDING, 0L, CaptureRoute.DIRECT, 1L, ClusterName.BLUE, "epoch-1", marker, marker == null ? null : true,
                ClusterName.BLUE, null, null, null);
    }

    private static PeerProbe.Result unreachable() {
        return new PeerProbe.Result(false, 0, null);
    }
}
