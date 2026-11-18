// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Minimal client for the Keycloak admin REST API of one node, authenticated as the bootstrap admin service account.
 * The client credentials grant creates no user session, so the tests' admin calls add no batches to the queue (D-27).
 */
public final class AdminClient {

    static final String CLIENT_ID = "switchyard-test-admin";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final String baseUrl;
    private final String clientSecret;

    AdminClient(String baseUrl, String clientSecret) {
        this.baseUrl = baseUrl;
        this.clientSecret = clientSecret;
    }

    /**
     * GETs a path below {@code /admin/realms}; returns {@code null} for {@code 404}.
     */
    public JsonNode get(String path) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/admin/realms" + path))
                .header("Authorization", "Bearer " + token())
                .timeout(Duration.ofSeconds(30))
                .GET().build();
        HttpResponse<String> response = send(request);
        if (response.statusCode() == 404) {
            return null;
        }
        if (response.statusCode() != 200) {
            throw new IllegalStateException("GET " + path + " returned " + response.statusCode() + ": " + response.body());
        }
        return read(response.body());
    }

    /**
     * POSTs JSON to a path below {@code /admin/realms} and expects a {@code 2xx} response.
     */
    public void post(String path, Object body) {
        HttpResponse<String> response = send(jsonPost(path, body));
        if (response.statusCode() / 100 != 2) {
            throw new IllegalStateException("POST " + path + " returned " + response.statusCode() + ": " + response.body());
        }
    }

    /**
     * PUTs JSON to a path below {@code /admin/realms} and expects a {@code 2xx} response.
     */
    public void put(String path, Object body) {
        HttpResponse<String> response = send(json("PUT", path, body));
        if (response.statusCode() / 100 != 2) {
            throw new IllegalStateException("PUT " + path + " returned " + response.statusCode() + ": " + response.body());
        }
    }

    /**
     * PUTs plain text to a path below {@code /admin/realms} and expects a {@code 2xx} response.
     */
    public void putText(String path, String text) {
        HttpResponse<String> response = send(HttpRequest.newBuilder(URI.create(baseUrl + "/admin/realms" + path))
                .header("Authorization", "Bearer " + token())
                .header("Content-Type", "text/plain")
                .timeout(Duration.ofSeconds(30))
                .PUT(HttpRequest.BodyPublishers.ofString(text)).build());
        if (response.statusCode() / 100 != 2) {
            throw new IllegalStateException("PUT " + path + " returned " + response.statusCode() + ": " + response.body());
        }
    }

    /**
     * DELETEs a path below {@code /admin/realms} and expects a {@code 2xx} response.
     */
    public void delete(String path) {
        HttpResponse<String> response = send(HttpRequest.newBuilder(URI.create(baseUrl + "/admin/realms" + path))
                .header("Authorization", "Bearer " + token())
                .timeout(Duration.ofSeconds(30))
                .DELETE().build());
        if (response.statusCode() / 100 != 2) {
            throw new IllegalStateException("DELETE " + path + " returned " + response.statusCode() + ": " + response.body());
        }
    }

    /**
     * POSTs JSON to a path below {@code /admin/realms} and returns the ID at the end of the {@code Location} header.
     */
    public String create(String path, Object body) {
        HttpResponse<String> response = send(jsonPost(path, body));
        if (response.statusCode() != 201) {
            throw new IllegalStateException("POST " + path + " returned " + response.statusCode() + ": " + response.body());
        }
        String location = response.headers().firstValue("Location").orElseThrow();
        return location.substring(location.lastIndexOf('/') + 1);
    }

    /**
     * Sends a JSON body to a path below {@code /admin/realms} and returns the response, whatever its status.
     */
    public HttpResponse<String> send(String method, String path, String json) {
        return send(HttpRequest.newBuilder(URI.create(baseUrl + "/admin/realms" + path))
                .header("Authorization", "Bearer " + token())
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30))
                .method(method, HttpRequest.BodyPublishers.ofString(json)).build());
    }

    private HttpRequest jsonPost(String path, Object body) {
        return json("POST", path, body);
    }

    private HttpRequest json(String method, String path, Object body) {
        try {
            return HttpRequest.newBuilder(URI.create(baseUrl + "/admin/realms" + path))
                    .header("Authorization", "Bearer " + token())
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(30))
                    .method(method, HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body))).build();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private String token() {
        String form = "grant_type=client_credentials&client_id=" + CLIENT_ID + "&client_secret=" + URLEncoder.encode(clientSecret, StandardCharsets.UTF_8);
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/realms/master/protocol/openid-connect/token"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(form)).build();
        HttpResponse<String> response = send(request);
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Admin login returned " + response.statusCode() + ": " + response.body());
        }
        return read(response.body()).get("access_token").asText();
    }

    private HttpResponse<String> send(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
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
