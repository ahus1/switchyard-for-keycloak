// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import io.quarkus.vertx.http.ManagementInterface;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.keycloak.switchyard.proxy.common.Role;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;

/**
 * The proxy's management root: a fixed page that says what the process is, without a version, state or control, and without contacting the controller (R-STA-39).
 * The controller registers nothing here, as its status page is on its regular listener.
 */
@ApplicationScoped
class ProxyIdentificationPage {

    static final String HTML = "<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"utf-8\"><title>Switchyard proxy</title></head>"
            + "<body><h1>Switchyard proxy</h1><p>This is a Switchyard proxy.</p></body></html>";

    @Inject
    SwitchyardConfig config;

    void register(@Observes ManagementInterface management) {
        if (config.role() != Role.PROXY) {
            return;
        }
        management.router().get("/").handler(ctx -> ctx.response()
                .setStatusCode(200)
                .putHeader("Content-Type", "text/html; charset=utf-8")
                .putHeader("Cache-Control", "no-store")
                .putHeader("Content-Security-Policy", "default-src 'none'; script-src 'none'; frame-ancestors 'none'")
                .putHeader("X-Content-Type-Options", "nosniff")
                .end(HTML));
    }
}
