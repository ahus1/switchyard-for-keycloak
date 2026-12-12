// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import io.vertx.core.Vertx;
import org.keycloak.switchyard.proxy.common.BearerAuth;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.state.StateStore;

/** Builds the controller's hold service for tests of other packages, whose fields are package-private. */
public final class ControllerHoldFixture {

    private ControllerHoldFixture() {
    }

    public static ControllerHold create(Vertx vertx, SwitchyardConfig config, SwitchyardEventStore store, StateStore modes) {
        ControllerHold hold = new ControllerHold();
        hold.vertx = vertx;
        hold.config = config;
        hold.store = store;
        hold.auth = new BearerAuth(config.secret());
        hold.modes = modes;
        return hold;
    }
}
