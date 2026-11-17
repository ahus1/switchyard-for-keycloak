// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import com.sun.net.httpserver.HttpServer;
import org.jboss.logmanager.ExtLogRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.BatchSummary;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.TokenRevoke;
import org.keycloak.switchyard.common.UserLogout;
import org.keycloak.switchyard.spi.SwitchyardConfig;

/**
 * A proxy that rejects a batch neither fails the request nor logs the batch contents (R-SPI-10, R-SPI-12).
 * A stalled proxy is covered on the containers by {@code CaptureIT}.
 */
class DispatcherTest {

    private static final String SECRET = "the-switchyard-secret";
    private static final String BODY = "{\"secretData\":\"the-password-hash\"}";

    private final List<String> messages = new ArrayList<>();
    private final Logger logger = Logger.getLogger(Dispatcher.class.getName());
    private final Handler handler = new Handler() {
        @Override
        public void publish(LogRecord record) {
            synchronized (messages) {
                messages.add(record instanceof ExtLogRecord ext ? ext.getFormattedMessage() : record.getMessage());
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };
    private HttpServer ingestion;

    @BeforeEach
    void start() throws IOException {
        ingestion = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ingestion.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        ingestion.start();
        logger.addHandler(handler);
    }

    @AfterEach
    void stop() {
        logger.removeHandler(handler);
        ingestion.stop(0);
    }

    @Test
    void rejectedBatchIsCountedAndLoggedWithoutItsContents() {
        Dispatcher dispatcher = new Dispatcher(new SwitchyardConfig(ClusterName.BLUE,
                URI.create("http://127.0.0.1:" + ingestion.getAddress().getPort() + "/ingest"), SECRET, Duration.ofSeconds(2), SwitchyardConfig.DEFAULT_RESYNC_MAX_ENTRIES,
                CaptureState.RECORDING, SwitchyardConfig.DEFAULT_CAPTURE_REFRESH_INTERVAL));
        BatchSummary summary = BatchSummary.of(UUID.randomUUID(), "realm", List.of(new UserLogout("u1"), new SessionLogout("s1", "u1", true), new SessionLogout("s1", "u1"),
                new SessionLogout("s2", null), new TokenRevoke("t1", 7L)));

        dispatcher.send(summary, BODY.getBytes(StandardCharsets.UTF_8));

        assertEquals(1, dispatcher.dispatchFailures());
        List<String> logged;
        synchronized (messages) {
            logged = List.copyOf(messages);
        }
        assertTrue(logged.stream().anyMatch(m -> m.contains("Dispatch failed for " + summary) && m.contains("503")), logged.toString());
        // R-SPI-25
        assertTrue(logged.stream().anyMatch(m -> m.endsWith("to resync, send {\"users\":[\"u1\"],\"sessions\":[{\"id\":\"s1\",\"userId\":\"u1\"},{\"id\":\"s2\"}],\"revokedTokens\":[{\"id\":\"t1\",\"expiresAt\":7}]}")),
                logged.toString());
        assertFalse(logged.stream().anyMatch(m -> m.contains(SECRET) || m.contains("the-password-hash")), logged.toString());
    }
}
