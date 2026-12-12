// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import io.quarkus.test.junit.callback.QuarkusTestBeforeClassCallback;
import io.quarkus.test.junit.callback.QuarkusTestBeforeEachCallback;
import io.quarkus.test.junit.callback.QuarkusTestMethodContext;
import org.eclipse.microprofile.config.ConfigProvider;

/** Holds each test of a proxy-role application until the proxy has its first configuration from the controller, which it fetches after the application started. */
public class ProxyReadyCallback implements QuarkusTestBeforeEachCallback, QuarkusTestBeforeClassCallback {

    @Override
    public void beforeClass(Class<?> testClass) {
        if (isProxy()) {
            awaitReady();
            StubController.reset();
        }
    }

    @Override
    public void beforeEach(QuarkusTestMethodContext context) {
        if (isProxy()) {
            awaitReady();
        }
    }

    private static boolean isProxy() {
        return "proxy".equals(ConfigProvider.getConfig().getOptionalValue("switchyard.role", String.class).orElse(""));
    }

    private static void awaitReady() {
        var config = ConfigProvider.getConfig();
        var port = config.getValue("quarkus.management.port", Integer.class);
        var http = HttpClient.newHttpClient();
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/q/health/ready")).build();
        var deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            try {
                if (http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 200) {
                    return;
                }
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (java.io.IOException e) {
                // the listener is not up yet
            }
        }
    }
}
