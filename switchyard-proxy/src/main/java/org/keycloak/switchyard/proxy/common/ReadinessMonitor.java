// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.ClusterName;

/**
 * Keeps a ready flag per cluster, which {@code CaptureMonitor} sets from the answer of the cluster's capture report (R-DLV-1, R-DLV-11).
 * The extension serves the report only after Keycloak's startup and migration, so a cluster counts as not ready until its first successful report.
 */
@ApplicationScoped
public class ReadinessMonitor {

    private static final Logger LOG = Logger.getLogger(ReadinessMonitor.class);

    private final Map<ClusterName, Boolean> ready = new EnumMap<>(ClusterName.class);
    private final List<Consumer<ClusterName>> readyListeners = new CopyOnWriteArrayList<>();

    public ReadinessMonitor() {
        for (ClusterName name : ClusterName.values()) {
            ready.put(name, false);
        }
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

    /** Records the answer of the cluster's capture report: ready on a parsed report with HTTP 200, not ready otherwise. */
    public void update(ClusterName name, boolean now) {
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
