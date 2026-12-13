// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.SimpleFormatter;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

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

    @Test
    void aConfirmedDepartureLogsAtInfo() {
        RoleStartup.depart(() -> CompletableFuture.completedFuture(true));
        assertEquals(1, records.size());
        assertEquals(Level.INFO, records.getFirst().getLevel());
        assertEquals("The controller recorded the departure", message());
    }

    @Test
    void anUnconfirmedDepartureLogsAtErrorWithTheCleanupAction() {
        RoleStartup.depart(() -> CompletableFuture.completedFuture(false));
        assertFailure();
    }

    @Test
    void aFailedDepartureLogsAtErrorWithItsCause() {
        RoleStartup.depart(() -> CompletableFuture.failedFuture(new IllegalStateException("controller unavailable")));
        assertFailure();
        assertTrue(message().contains("controller unavailable"));
    }

    @Test
    void aDepartureTimeoutLogsAtErrorAndLetsShutdownContinue() {
        RoleStartup.depart(CompletableFuture::new);
        assertFailure();
        assertTrue(message().contains("TimeoutException"));
    }

    private void assertFailure() {
        assertEquals(1, records.size());
        assertEquals(Level.SEVERE, records.getFirst().getLevel());
        assertTrue(message().startsWith("The controller did not confirm the departure"));
        assertTrue(message().contains("verify this proxy is stopped, then report it as fenced if it remains active"));
    }

    private String message() {
        return new SimpleFormatter().formatMessage(records.getFirst());
    }
}
