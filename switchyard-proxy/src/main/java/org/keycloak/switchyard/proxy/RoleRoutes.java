// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import io.vertx.ext.web.Router;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.routing.PublicRoutes;

/**
 * Registers the routes of the process's role on the regular listener: the controller its protocol and management routes, the proxy the public ones (R-PRX-9, R-PRX-142).
 * The other role's routes are never created, so nothing of them can answer.
 */
@ApplicationScoped
class RoleRoutes {

    @Inject
    SwitchyardConfig config;

    @Inject
    Instance<ControllerProtocolRoutes> protocol;

    @Inject
    Instance<ManagementRoutes> management;

    @Inject
    Instance<PublicRoutes> publicRoutes;

    void register(@Observes Router router) {
        switch (config.role()) {
            case CONTROLLER -> {
                // the protocol routes first, as they authenticate their own prefix
                protocol.get().register(router);
                management.get().register(router);
            }
            case PROXY -> publicRoutes.get().register(router);
        }
    }
}
