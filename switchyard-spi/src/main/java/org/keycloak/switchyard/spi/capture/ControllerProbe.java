// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.keycloak.switchyard.common.Admission;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.spi.SwitchyardConfig;

/** Checks whether the controller's queue for the other cluster accepts batches, and whether that cluster is ready (R-PRX-167). */
final class ControllerProbe {

    static final String ADMISSION_PATH = "/q/switchyard/admission";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final URI url;
    private final String secret;
    private final HttpClient http;

    ControllerProbe(SwitchyardConfig config) {
        this(config.controllerUrl(), config.cluster(), config.secret());
    }

    ControllerProbe(URI controllerUrl, ClusterName source, String secret) {
        this.url = controllerUrl == null ? null
                : URI.create(controllerUrl.toString().replaceAll("/+$", "") + ADMISSION_PATH + "?source=" + source.name());
        this.secret = secret;
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(TIMEOUT).build();
    }

    /** The controller's answer, or {@code null} when it gave none that can be read. */
    Admission probe() {
        if (url == null) {
            return null;
        }
        HttpRequest request = HttpRequest.newBuilder(url)
                .timeout(TIMEOUT)
                .header("Authorization", "Bearer " + secret)
                .GET()
                .build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200 ? MAPPER.readValue(response.body(), Admission.class) : null;
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }
}
