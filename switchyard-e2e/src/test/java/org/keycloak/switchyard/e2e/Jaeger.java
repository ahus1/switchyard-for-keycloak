// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Reads traces from the environment's Jaeger through its query API. */
final class Jaeger {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private final String url;

    Jaeger(SwitchyardEnvironment environment) {
        this.url = environment.jaegerUrl();
    }

    /** The traces of a service that started at or after the time and have a span of the operation, at most 50. */
    List<Trace> traces(String service, String operation, long startMicros) {
        JsonNode traces = query("/api/traces?service=" + service + "&limit=50&start=" + startMicros + "&operation="
                + URLEncoder.encode(operation, StandardCharsets.UTF_8));
        return traces.path("data").valueStream().map(Trace::new).toList();
    }

    /** One trace with all its spans. */
    Trace trace(String traceId) {
        return new Trace(query("/api/traces/" + traceId).get("data").get(0));
    }

    private JsonNode query(String path) {
        try {
            HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(url + path)).build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 404) {
                return JSON.createObjectNode();
            }
            assertEquals(200, response.statusCode(), response.body());
            return JSON.readTree(response.body());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    static String tag(JsonNode span, String key) {
        for (JsonNode tag : span.get("tags")) {
            if (key.equals(tag.get("key").asText())) {
                return tag.get("value").asText();
            }
        }
        return null;
    }

    /** A trace in the format of Jaeger's query API. */
    record Trace(JsonNode json) {

        String id() {
            return json.get("traceID").asText();
        }

        List<JsonNode> spans() {
            return json.get("spans").valueStream().toList();
        }

        List<JsonNode> all(String operation) {
            return spans().stream().filter(span -> operation.equals(span.get("operationName").asText())).toList();
        }

        JsonNode first(String operation) {
            return all(operation).stream().findFirst().orElse(null);
        }

        JsonNode single(String operation) {
            List<JsonNode> matching = all(operation);
            assertEquals(1, matching.size(), operation);
            return matching.getFirst();
        }

        String service(JsonNode span) {
            return json.get("processes").get(span.get("processID").asText()).get("serviceName").asText();
        }

        JsonNode parent(JsonNode span) {
            for (JsonNode reference : span.path("references")) {
                if ("CHILD_OF".equals(reference.get("refType").asText())) {
                    String id = reference.get("spanID").asText();
                    return spans().stream().filter(candidate -> id.equals(candidate.get("spanID").asText())).findFirst().orElse(null);
                }
            }
            return null;
        }

        boolean isAncestor(JsonNode ancestor, JsonNode span) {
            for (JsonNode current = parent(span); current != null; current = parent(current)) {
                if (ancestor.get("spanID").asText().equals(current.get("spanID").asText())) {
                    return true;
                }
            }
            return false;
        }
    }
}
