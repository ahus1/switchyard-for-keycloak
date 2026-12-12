// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import io.vertx.core.Vertx;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.freeze.ProxyRules;
import org.keycloak.switchyard.proxy.freeze.WriteGate;
import org.keycloak.switchyard.proxy.freeze.WriteStats;
import org.keycloak.switchyard.proxy.routing.ControllerHoldCaller;
import org.keycloak.switchyard.proxy.routing.RequestHold;
import org.keycloak.switchyard.proxy.state.ControllerClient;
import org.keycloak.switchyard.proxy.state.HttpControllerTransport;
import org.keycloak.switchyard.proxy.state.LocalAdmission;
import org.keycloak.switchyard.proxy.state.ProxyCounters;

/**
 * The proxy role's services: the admission of public requests, the transport to the controller, the client that applies its desired state and the caller of its hold.
 * They are created only in the proxy role, where {@link RoleStartup} validates the options they need and starts the client.
 */
@ApplicationScoped
class ProxyRoleBeans {

    private static final Duration LIFETIME_GRACE = Duration.ofMinutes(5);
    /** A little above the hold timeout, which the proxy enforces itself, so only an unreachable controller ends a call first. */
    private static final Duration HOLD_RESPONSE_MARGIN = Duration.ofSeconds(2);

    @Produces
    @Singleton
    LocalAdmission localAdmission() {
        return new LocalAdmission(System::nanoTime);
    }

    @Produces
    @Singleton
    HttpControllerTransport controllerTransport(Vertx vertx, SwitchyardConfig config) {
        return new HttpControllerTransport(vertx, RoleStartup.controllerUrl(config), config.secret(), config.connection().maxLifetime(), LIFETIME_GRACE);
    }

    @Produces
    @Singleton
    ControllerClient controllerClient(Vertx vertx, SwitchyardConfig config, HttpControllerTransport transport, LocalAdmission admission, WriteGate gate, WriteStats writeStats,
            RequestHold hold,
            @ConfigProperty(name = "quarkus.application.version") String version) {
        ControllerClient.Scheduler scheduler = (delay, task) -> {
            long timer = vertx.setTimer(Math.max(1, delay.toMillis()), id -> task.run());
            return () -> vertx.cancelTimer(timer);
        };
        ControllerClient client = new ControllerClient(RoleStartup.instanceId(config), UUID.randomUUID().toString(), version, transport, scheduler,
                ThreadLocalRandom.current()::nextDouble, ControllerClient.Timing.DEFAULT, admission, ProxyRules::prepare, (previous, next) -> {
                    ProxyRules.resetForReload(previous, next, gate::resetLogs);
                    writeStats.applied(previous, next);
                });
        client.counters(() -> counters(hold, writeStats));
        return client;
    }

    /** The proxy's own counts, as its next poll reports them; they stay the proxy's and keep their reset rules (R-STA-18). */
    static ProxyCounters counters(RequestHold hold, WriteStats writeStats) {
        Map<String, ProxyCounters.Target> targets = new LinkedHashMap<>();
        for (ClusterName cluster : ClusterName.values()) {
            targets.put(cluster.name(), new ProxyCounters.Target(hold.held(cluster), hold.timeouts(cluster), hold.overflows(cluster)));
        }
        Map<String, Long> refused = new LinkedHashMap<>();
        writeStats.refused().forEach((code, count) -> refused.put(code.name(), count));
        return ProxyCounters.of(targets, refused, writeStats.since(), writeStats.unknown());
    }

    @Produces
    @Singleton
    ControllerHoldCaller controllerHoldCaller(SwitchyardConfig config, HttpControllerTransport transport, ControllerClient client) {
        return new ControllerHoldCaller(transport, client, ControllerClient.Timing.DEFAULT.connectTimeout(), config.hold().timeout().plus(HOLD_RESPONSE_MARGIN));
    }
}
