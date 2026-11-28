// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.proxy.freeze.OperatorRules;
import org.keycloak.switchyard.proxy.queue.ShutdownReport;
import org.keycloak.switchyard.proxy.routing.CutoverRun;
import org.keycloak.switchyard.proxy.state.StateStore;

/**
 * Records the rules file in effect, the start and the graceful stop of the proxy in the timeline, so the report of an upgrade shows each restart (R-STA-21, R-STA-22).
 * The start and the stop are recorded only while Switchyard records or a drain is open; the state file's {@code running} is kept always (D-199).
 */
@ApplicationScoped
public class LifecycleRecorder {

    private static final Logger LOG = Logger.getLogger(LifecycleRecorder.class);

    @Inject
    StateStore states;

    @Inject
    OperatorRules operatorRules;

    @Inject
    CutoverRun cutoverRun;

    @ConfigProperty(name = "quarkus.application.version")
    String version;

    void onStart(@Observes StartupEvent event) {
        String hash = operatorRules.hash().orElse(null);
        if (hash != null) {
            states.recordRules(hash, "start");
        }
        states.recordStart(version, hash);
    }

    /** Runs before {@link ShutdownReport}, which reports the batches that the shutdown discards. */
    void onStop(@Observes @Priority(2000) ShutdownEvent event) {
        try {
            states.recordStop(cutoverRun.counters());
        } catch (StateStore.StateWriteException e) {
            LOG.warnf("Cannot record the stop of the proxy: %s", e.getMessage());
        }
    }
}
