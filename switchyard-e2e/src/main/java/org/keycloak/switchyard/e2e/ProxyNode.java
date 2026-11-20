// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;

/**
 * The proxy container of the environment, reachable from the test JVM through mapped ports (D-10).
 */
public final class ProxyNode {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final GenericContainer<?> container;
    private final String secret;
    private final String publicUrl;
    private final String managementUrl;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    ProxyNode(GenericContainer<?> container, String secret) {
        this.container = container;
        this.secret = secret;
        this.publicUrl = "http://" + container.getHost() + ":" + container.getMappedPort(8080);
        this.managementUrl = "http://" + container.getHost() + ":" + container.getMappedPort(9000);
    }

    /** The public listener as mapped to the test JVM; it is also the {@code --hostname} of both clusters. */
    public String publicUrl() {
        return publicUrl;
    }

    /** The management interface as mapped to the test JVM. */
    public String managementUrl() {
        return managementUrl;
    }

    /** The body of {@code GET /q/switchyard/status}. */
    public JsonNode status() {
        HttpResponse<String> response = send(authorized("/q/switchyard/status").GET());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Status returned " + response.statusCode() + ": " + response.body());
        }
        return read(response.body());
    }

    /** Sets the desired capture state ({@code RECORDING} or {@code SLEEPING}) as an operator would; returns the capture status of both clusters. */
    public JsonNode capture(String state) {
        HttpResponse<String> response = send(authorized("/q/switchyard/capture")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"state\":\"" + state + "\"}")));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Capture " + state + " returned " + response.statusCode() + ": " + response.body());
        }
        return read(response.body());
    }

    /** Switches the mode; throws when the proxy refuses the transition. */
    public void cutover(String mode) {
        HttpResponse<String> response = send(authorized("/q/switchyard/cutover?mode=" + mode).POST(HttpRequest.BodyPublishers.noBody()));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Cutover to " + mode + " returned " + response.statusCode() + ": " + response.body());
        }
    }

    /** Requests {@code POST /q/switchyard/queue/purge} for a target cluster and returns the response. */
    public HttpResponse<String> purge(String target) {
        return send(authorized("/q/switchyard/queue/purge")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"target\":\"" + target + "\"}")));
    }

    /** Freezes the proxy with {@code docker pause}, so its ports accept connections but nothing answers. */
    public void pause() {
        DockerClientFactory.instance().client().pauseContainerCmd(container.getContainerId()).exec();
    }

    public void unpause() {
        DockerClientFactory.instance().client().unpauseContainerCmd(container.getContainerId()).exec();
    }

    GenericContainer<?> container() {
        return container;
    }

    public String logs() {
        return container.getLogs();
    }

    /** Whether a dump of the proxy's whole heap, unreachable objects included, contains the text in Latin-1 or UTF-8. */
    public boolean heapContains(String text) {
        String dump = "/deployments/data/heap.hprof";
        try {
            var dumped = container.execInContainer("jcmd", "1", "GC.heap_dump", "-all", "-overwrite", dump);
            if (dumped.getExitCode() != 0 || !dumped.getStdout().contains("Heap dump file created")) {
                throw new IllegalStateException("The heap dump failed: " + dumped.getStdout() + dumped.getStderr());
            }
            try {
                var found = container.execInContainer("grep", "-q", "-a", "-F", text, dump);
                if (found.getExitCode() > 1) {
                    throw new IllegalStateException("Searching the heap dump failed: " + found.getStderr());
                }
                return found.getExitCode() == 0;
            } finally {
                container.execInContainer("rm", "-f", dump);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private HttpRequest.Builder authorized(String path) {
        return HttpRequest.newBuilder(URI.create(managementUrl() + path))
                .header("Authorization", "Bearer " + secret)
                .timeout(Duration.ofSeconds(10));
    }

    private HttpResponse<String> send(HttpRequest.Builder request) {
        try {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static JsonNode read(String body) {
        try {
            return MAPPER.readTree(body);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
