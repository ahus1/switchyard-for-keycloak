// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import io.vertx.core.Vertx;
import io.vertx.ext.web.client.WebClient;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.ClusterName;

/**
 * Polls each cluster's {@code /health/ready} and keeps a ready flag per cluster (R-DLV-1, R-DLV-7).
 * A cluster counts as not ready until its first successful probe.
 */
@ApplicationScoped
public class ReadinessMonitor {

    private static final Logger LOG = Logger.getLogger(ReadinessMonitor.class);

    private final Vertx vertx;
    private final SwitchyardConfig config;
    private final WebClient client;
    private final Map<ClusterName, Boolean> ready = new EnumMap<>(ClusterName.class);
    private final List<Consumer<ClusterName>> readyListeners = new CopyOnWriteArrayList<>();
    private volatile boolean closed;

    @Inject
    public ReadinessMonitor(Vertx vertx, SwitchyardConfig config) {
        this.vertx = vertx;
        this.config = config;
        this.client = WebClient.create(vertx);
        for (ClusterName name : ClusterName.values()) {
            ready.put(name, false);
        }
    }

    @PostConstruct
    public void start() {
        for (ClusterName name : ClusterName.values()) {
            probe(name);
        }
    }

    @PreDestroy
    public void close() {
        closed = true;
        client.close();
    }

    public boolean isReady(ClusterName cluster) {
        synchronized (ready) {
            return ready.get(cluster);
        }
    }

    /** Registers a listener that runs each time a cluster turns from not ready to ready. */
    public void onReady(Consumer<ClusterName> listener) {
        readyListeners.add(listener);
    }

    private void probe(ClusterName name) {
        if (closed) {
            return;
        }
        String url = config.clusters().of(name).managementUrl().toString().replaceAll("/+$", "") + "/health/ready";
        client.getAbs(url)
                .timeout(config.readiness().timeout().toMillis())
                .send()
                .onComplete(result -> {
                    boolean ok = result.succeeded() && result.result().statusCode() == 200;
                    if (!ok) {
                        LOG.debugf("Cluster %s is not ready: %s", name,
                                result.succeeded() ? "HTTP " + result.result().statusCode() : result.cause().toString());
                    }
                    update(name, ok);
                    if (!closed) {
                        vertx.setTimer(Math.max(1, config.readiness().interval().toMillis()), id -> probe(name));
                    }
                });
    }

    private void update(ClusterName name, boolean now) {
        boolean before;
        synchronized (ready) {
            before = ready.put(name, now);
        }
        if (before != now) {
            LOG.infof("Cluster %s is %s", name, now ? "ready" : "not ready");
            if (now) {
                readyListeners.forEach(listener -> listener.accept(name));
            }
        }
    }
}
