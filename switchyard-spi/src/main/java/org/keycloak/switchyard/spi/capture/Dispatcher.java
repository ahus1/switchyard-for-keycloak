// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.atomic.AtomicLong;

import org.jboss.logging.Logger;
import org.keycloak.common.Version;
import org.keycloak.switchyard.common.WireHeaders;
import org.keycloak.switchyard.spi.SwitchyardConfig;
import org.keycloak.switchyard.spi.UserLocks;

/**
 * Sends serialized batches to the proxy and counts failures; one instance per node (R-SPI-10, R-SPI-12).
 */
public final class Dispatcher {

    private static final Logger LOG = Logger.getLogger(Dispatcher.class);

    private final SwitchyardConfig config;
    private final UserLocks locks = new UserLocks();
    private final HttpClient http;
    private final AtomicLong dispatchFailures = new AtomicLong();
    private final AtomicLong captureFailures = new AtomicLong();

    public Dispatcher(SwitchyardConfig config) {
        this.config = config;
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(config.dispatchTimeout()).build();
    }

    SwitchyardConfig config() {
        return config;
    }

    UserLocks locks() {
        return locks;
    }

    /**
     * Sends the batch and waits at most the dispatch timeout; never throws, so the end-user request completes (C-5).
     */
    void send(BatchSummary summary, byte[] body) {
        HttpRequest request = HttpRequest.newBuilder(config.ingestionUrl())
                .timeout(config.dispatchTimeout())
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + config.secret())
                .header(WireHeaders.KEYCLOAK_VERSION, Version.VERSION)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        try {
            HttpResponse<Void> response = http.send(request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() / 100 == 2) {
                LOG.debugf("Dispatched %s", summary);
            } else {
                dispatchFailed(summary, "the proxy responded " + response.statusCode());
            }
        } catch (IOException e) {
            dispatchFailed(summary, e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            dispatchFailed(summary, "interrupted");
        }
    }

    private void dispatchFailed(BatchSummary summary, String reason) {
        long failures = dispatchFailures.incrementAndGet();
        LOG.warnf("Dispatch failed for %s: %s", summary, reason);
        LOG.debugf("Dispatch failures: %d", failures);
    }

    void captureFailed(String realm, String targets, RuntimeException e) {
        long failures = captureFailures.incrementAndGet();
        LOG.warnf("Capture failed in realm %s for %s: %s", realm, targets, e.toString());
        LOG.debugf("Capture failures: %d", failures);
    }

    public long dispatchFailures() {
        return dispatchFailures.get();
    }

    public long captureFailures() {
        return captureFailures.get();
    }
}
