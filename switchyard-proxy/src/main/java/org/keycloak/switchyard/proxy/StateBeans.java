// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.runtime.Startup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Disposes;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.proxy.common.Sequencer;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.ingestion.InMemorySequencer;
import org.keycloak.switchyard.proxy.queue.InMemoryEventStore;
import org.keycloak.switchyard.proxy.queue.SpillDirectory;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.routing.CutoverRun;
import org.keycloak.switchyard.proxy.routing.Routing;
import org.keycloak.switchyard.proxy.state.ControllerStatus;
import org.keycloak.switchyard.proxy.state.FileStateStore;
import org.keycloak.switchyard.proxy.state.InMemoryStateStore;
import org.keycloak.switchyard.proxy.state.ProxyMembership;
import org.keycloak.switchyard.proxy.state.StateStore;

/** Wires the single-instance state seams and the clock as CDI beans (C-12). */
@ApplicationScoped
class StateBeans {

    private static final Logger LOG = Logger.getLogger(StateBeans.class);

    @Produces
    @ApplicationScoped
    Clock clock() {
        return Clock.systemUTC();
    }

    @Produces
    @ApplicationScoped
    Sequencer sequencer() {
        return new InMemorySequencer();
    }

    @Produces
    @ApplicationScoped
    SwitchyardEventStore eventStore(Sequencer sequencer, Clock clock, SpillDirectory spill, ObjectMapper mapper) {
        return new InMemoryEventStore(sequencer, clock, spill.enabled() ? spill.directory() : null, mapper);
    }

    void closeEventStore(@Disposes SwitchyardEventStore store) {
        store.close();
    }

    /** Created at startup, so a state directory or file the proxy cannot use stops it (R-PRX-30, R-PRX-34). */
    @Produces
    @ApplicationScoped
    @Startup
    StateStore stateStore(SwitchyardConfig config, Clock clock) {
        if (!config.state().enabled()) {
            return new InMemoryStateStore(config.initialMode(), clock);
        }
        try {
            FileStateStore store = FileStateStore.open(Path.of(config.state().directory()), config.initialMode(), clock);
            LOG.infof("Starting in mode %s with the state file in %s", store.current().mode(), config.state().directory());
            return store;
        } catch (IllegalStateException e) {
            LOG.error(e.getMessage());
            throw e;
        }
    }

    /** The one membership that registration, reports, the capture barrier and the cutover share, so none works from a view of its own (D-312). */
    @Produces
    @Singleton
    ProxyMembership proxyMembership(StateStore store) {
        return new ProxyMembership(store);
    }

    /** The status of the known proxies; no rules distribution or capture barrier runs before the roles split (T-339), so it names none of their blockers. */
    @Produces
    @Singleton
    ControllerStatus controllerStatus(StateStore store, ProxyMembership membership, CutoverRun cutover, Clock clock) {
        return new ControllerStatus(store, membership, () -> null, List::of, List::of,
                state -> state.closing(clock.instant()) ? cutover.coordination().proxiesWaiting(Routing.defaultCluster(state.mode()).peer()) : List.of());
    }
}
