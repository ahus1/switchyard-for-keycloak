// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.SimpleFormatter;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.proxy.common.Role;

class RoleStartupTest {

    private final List<LogRecord> records = new ArrayList<>();
    private final java.util.logging.Logger logger = java.util.logging.Logger.getLogger(RoleStartup.class.getName());
    private final Handler handler = new Handler() {
        @Override
        public void publish(LogRecord record) {
            records.add(record);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    @BeforeEach
    void captureLogs() {
        logger.addHandler(handler);
    }

    @AfterEach
    void stopCapturingLogs() {
        logger.removeHandler(handler);
    }

    private static final Duration TIME = Duration.ofMillis(200);
    private int closed;

    // R-LOG-11
    @Test
    void theCompletedShutdownLogsAtInfoWithTheRoleInstanceAndVersion() {
        RoleStartup.completion = RoleStartup.completionLine(Role.PROXY, "pod-1", "0.6.0");
        RoleStartup.onShutdownComplete(new Object());
        RoleStartup.completion = RoleStartup.completionLine(Role.CONTROLLER, null, "0.6.0");
        RoleStartup.onShutdownComplete(new Object());
        RoleStartup.completion = null;

        assertEquals(List.of(Level.INFO, Level.INFO), records.stream().map(LogRecord::getLevel).toList());
        assertEquals(List.of("Completed the graceful shutdown of the proxy role, instance pod-1, version 0.6.0",
                "Completed the graceful shutdown of the controller role, version 0.6.0"), records.stream().map(LogRecord::getMessage).toList());
    }

    @Test
    void aConfirmedDepartureLogsAtInfoWithTheProxy() {
        RoleStartup.depart("pod-1", () -> TIME, time -> CompletableFuture.completedFuture(true), () -> closed++);
        assertEquals(1, records.size());
        assertEquals(Level.INFO, records.getFirst().getLevel());
        assertEquals("The controller recorded the departure of proxy pod-1", message());
        assertEquals(0, closed);
    }

    @Test
    void anUnconfirmedDepartureLogsAtErrorWithTheProxyAndTheCleanupAction() {
        RoleStartup.depart("pod-1", () -> TIME, time -> CompletableFuture.completedFuture(false), () -> closed++);
        assertFailure();
        assertTrue(message().contains("proxy pod-1"));
    }

    @Test
    void aFailedDepartureLogsAtErrorWithItsCauseAndClosesTheClient() {
        RoleStartup.depart("pod-1", () -> TIME, time -> CompletableFuture.failedFuture(new IllegalStateException("controller unavailable")), () -> closed++);
        assertFailure();
        assertTrue(message().contains("controller unavailable"));
        assertEquals(1, closed);
    }

    @Test
    void aClientThatDoesNotAnswerIsClosedAtTheEndOfTheTimeAndNotWaitedForLonger() {
        long start = System.nanoTime();
        RoleStartup.depart("pod-1", () -> TIME, time -> new CompletableFuture<>(), () -> closed++);
        assertTrue(System.nanoTime() - start < Duration.ofSeconds(2).toNanos());
        assertFailure();
        assertTrue(message().contains("TimeoutException"));
        assertEquals(1, closed);
    }

    @Test
    void withoutTimeLeftNothingIsSentOrWaitedForAndTheClientIsClosed() {
        for (Duration none : List.of(Duration.ZERO, Duration.ofSeconds(-1))) {
            records.clear();
            RoleStartup.depart("pod-1", () -> none.isNegative() ? Duration.ZERO : none, time -> {
                throw new AssertionError("no departure without time");
            }, () -> closed++);
            assertFailure();
            assertTrue(message().contains("no time of the shutdown timeout remained"));
        }
        assertEquals(2, closed);
    }

    @Test
    void theDepartureGetsTheTimeThatIsLeft() {
        Duration[] given = new Duration[1];
        RoleStartup.depart("pod-1", () -> TIME, time -> {
            given[0] = time.get();
            return CompletableFuture.completedFuture(true);
        }, () -> closed++);
        assertEquals(TIME, given[0]);
    }

    private static Supplier<Duration> countdown(long[] now, Duration total) {
        long end = now[0] + total.toNanos();
        return () -> Duration.ofNanos(Math.max(0, end - now[0]));
    }

    @Test
    void timeSpentInTheDepartureCallShortensTheWait() {
        long[] now = {0};
        long began = System.nanoTime();
        RoleStartup.depart("pod-1", countdown(now, Duration.ofMillis(300)), time -> {
            now[0] += Duration.ofMillis(250).toNanos();
            return new CompletableFuture<>();
        }, () -> closed++);
        assertTrue(System.nanoTime() - began < Duration.ofMillis(280).toNanos(), "the wait did not restart the budget");
        assertEquals(1, closed);
        assertFailure();
    }

    @Test
    void aCallThatUsedTheWholeTimeDoesNotWait() {
        long[] now = {0};
        long began = System.nanoTime();
        RoleStartup.depart("pod-1", countdown(now, Duration.ofSeconds(5)), time -> {
            now[0] += Duration.ofSeconds(6).toNanos();
            return new CompletableFuture<>();
        }, () -> closed++);
        assertTrue(System.nanoTime() - began < Duration.ofSeconds(1).toNanos());
        assertEquals(1, closed);
    }

    @Test
    void aConfirmationThatIsAlreadyCompleteButProcessedAfterTheTimeRanOutIsUnconfirmed() {
        long[] now = {0};
        RoleStartup.depart("pod-1", countdown(now, Duration.ofSeconds(5)), time -> {
            now[0] += Duration.ofSeconds(6).toNanos();
            return CompletableFuture.completedFuture(true);
        }, () -> closed++);
        assertFailure();
        assertTrue(message().contains("did not confirm"));
    }

    @Test
    void timeThatPassedBeforeTheClientWasCalledIsNotGivenBack() {
        long[] now = {0};
        Supplier<Duration> remaining = countdown(now, Duration.ofSeconds(5));
        now[0] += Duration.ofSeconds(2).toNanos();
        Duration[] given = new Duration[1];
        RoleStartup.depart("pod-1", remaining, time -> {
            given[0] = time.get();
            return CompletableFuture.completedFuture(true);
        }, () -> closed++);
        assertEquals(Duration.ofSeconds(3), given[0]);
    }

    private void assertFailure() {
        assertEquals(1, records.size());
        assertEquals(Level.SEVERE, records.getFirst().getLevel());
        assertTrue(message().startsWith("The controller did not confirm the departure") || message().startsWith("The departure of proxy pod-1 was not reported"));
        assertTrue(message().contains("verify this proxy is stopped, then report it as fenced if it remains active"));
    }

    private String message() {
        return new SimpleFormatter().formatMessage(records.getFirst());
    }
}
