// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/**
 * The public port answers 404 for every form of the extension's paths that Keycloak resolves to its endpoints (T-69, R-PRX-39, R-PRX-40).
 */
class PublicBlockIT {

    private static final String REALM = SwitchyardEnvironment.REALM;

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    @Test
    void everyFormThatReachesTheExtensionOnBlueAnswers404ThroughTheProxy() throws Exception {
        List<String> paths = List.of(
                "/realms/" + REALM + "/switchyard/apply",
                "/admin/realms/" + REALM + "/switchyard/resync",
                "/realms/" + REALM + "/switchyard/resync",
                "/realms/" + REALM + "/switchyard/outcomes",
                "/realms/" + REALM + "/%73witchyard/apply",
                "/admin/realms/" + REALM + "/%73witchyard/resync",
                "/realms/" + REALM + "/./switchyard/apply",
                "/realms/" + REALM + "/x/../switchyard/apply",
                "/realms/" + REALM + "/x/%2e%2e/switchyard/apply",
                "//realms//" + REALM + "//switchyard/apply",
                "/admin//realms/" + REALM + "//switchyard/resync",
                "/realms/" + REALM + "/switchyard;a=b/apply",
                "/realms;x=y/" + REALM + "/switchyard/apply",
                "/admin;x=y/realms/" + REALM + "/switchyard/resync");
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()) {
            for (String path : paths) {
                int direct = status(http, environment.blueNode().baseUrl() + path);
                assertNotEquals(404, direct, "BLUE directly: " + path);
                assertEquals(404, status(http, environment.publicUrl() + path), "through the proxy: " + path);
            }
        }
    }

    private static int status(HttpClient http, String url) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{}")).build();
        return http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode();
    }
}
