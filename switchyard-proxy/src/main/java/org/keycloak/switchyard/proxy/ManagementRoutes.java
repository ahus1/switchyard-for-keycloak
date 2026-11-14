// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import io.quarkus.vertx.http.ManagementInterface;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;

/** Registers the routes under {@code /q/switchyard/} on the management interface only (C-11). */
@ApplicationScoped
public class ManagementRoutes {

    void register(@Observes ManagementInterface management) {
        // Quarkus starts the management listener only when a route is registered.
        management.router().route("/q/switchyard/*").handler(ctx -> ctx.next());
        // Ingestion, status and cutover routes are added by later tasks.
    }
}
