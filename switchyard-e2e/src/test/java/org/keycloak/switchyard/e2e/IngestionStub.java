// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.testcontainers.Testcontainers;

/**
 * Stands in for the proxy's ingestion endpoint in the test JVM, reachable from the containers; records batches in arrival order.
 */
final class IngestionStub implements AutoCloseable {

    enum Mode { ACCEPT, STALL, REJECT }

    record Received(String body, SwitchyardBatch batch) {
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final List<Received> received = new ArrayList<>();
    private final AtomicLong seqId = new AtomicLong();
    private volatile Mode mode = Mode.ACCEPT;

    private IngestionStub(HttpServer server) {
        this.server = server;
    }

    static IngestionStub start() {
        try {
            IngestionStub stub = new IngestionStub(HttpServer.create(new InetSocketAddress(0), 0));
            stub.server.createContext("/", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                synchronized (stub.received) {
                    stub.received.add(new Received(body, MAPPER.readValue(body, SwitchyardBatch.class)));
                }
                switch (stub.mode) {
                    case ACCEPT -> {
                        byte[] response = ("{\"seqId\":" + stub.seqId.incrementAndGet() + ",\"outcome\":\"queued\"}").getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().add("Content-Type", "application/json");
                        exchange.sendResponseHeaders(200, response.length);
                        exchange.getResponseBody().write(response);
                    }
                    case STALL -> {
                        try {
                            Thread.sleep(10_000);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        exchange.sendResponseHeaders(503, -1);
                    }
                    case REJECT -> exchange.sendResponseHeaders(503, -1);
                }
                exchange.close();
            });
            stub.server.setExecutor(stub.executor);
            stub.server.start();
            Testcontainers.exposeHostPorts(stub.server.getAddress().getPort());
            return stub;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The ingestion URL as the containers see it. */
    String url() {
        return "http://host.testcontainers.internal:" + server.getAddress().getPort() + "/ingest";
    }

    void mode(Mode mode) {
        this.mode = mode;
    }

    List<Received> received() {
        synchronized (received) {
            return List.copyOf(received);
        }
    }

    void clear() {
        synchronized (received) {
            received.clear();
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
