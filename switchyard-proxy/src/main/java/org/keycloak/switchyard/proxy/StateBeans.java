// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Vertx;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Disposes;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.Sequencer;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.freeze.RulesDistribution;
import org.keycloak.switchyard.proxy.freeze.RulesFile;
import org.keycloak.switchyard.proxy.ingestion.InMemorySequencer;
import org.keycloak.switchyard.proxy.queue.InMemoryEventStore;
import org.keycloak.switchyard.proxy.queue.OutcomeCallbacks;
import org.keycloak.switchyard.proxy.queue.OutcomeLedger;
import org.keycloak.switchyard.proxy.queue.SpillDirectory;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.routing.CutoverRun;
import org.keycloak.switchyard.proxy.routing.DesiredStates;
import org.keycloak.switchyard.proxy.routing.Routing;
import org.keycloak.switchyard.proxy.routing.RoutingDecisions;
import org.keycloak.switchyard.proxy.state.CaptureBarrier;
import org.keycloak.switchyard.proxy.state.ControllerStatus;
import org.keycloak.switchyard.proxy.state.FileStateStore;
import org.keycloak.switchyard.proxy.state.InMemoryStateStore;
import org.keycloak.switchyard.proxy.state.ProxyMembership;
import org.keycloak.switchyard.proxy.state.StateStore;

/** Wires the controller's single-instance state seams, its distribution of the desired state and the clock as CDI beans (C-12). */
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
    SwitchyardEventStore eventStore(Sequencer sequencer, Clock clock, SpillDirectory spill, ObjectMapper mapper, OutcomeLedger ledger) {
        InMemoryEventStore store = new InMemoryEventStore(sequencer, clock, spill.enabled() ? spill.directory() : null, mapper);
        store.trackOutcomes(ledger);
        return store;
    }

    /** What became of the protected items of each dispatch attempt, within the sending window of each direction (R-DLV-30, R-DLV-31). */
    @Produces
    @Singleton
    OutcomeLedger outcomeLedger() {
        return new OutcomeLedger();
    }

    /** Reports the settled outcomes to their source clusters (R-DLV-25, R-DLV-28, R-DLV-32). */
    @Produces
    @Singleton
    OutcomeCallbacks outcomeCallbacks(Vertx vertx, SwitchyardConfig config, OutcomeLedger ledger, SwitchyardEventStore store, ReadinessMonitor readiness,
            ObjectMapper mapper) {
        OutcomeCallbacks callbacks = new OutcomeCallbacks(vertx, config, ledger, store, readiness, mapper);
        callbacks.start();
        return callbacks;
    }

    void closeOutcomeCallbacks(@Disposes OutcomeCallbacks callbacks) {
        callbacks.close();
    }

    void closeEventStore(@Disposes SwitchyardEventStore store) {
        store.close();
    }

    /** Created at the start of the controller by {@link RoleStartup}, so a state directory or file the proxy cannot use stops it (R-PRX-30, R-PRX-34). */
    @Produces
    @ApplicationScoped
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

    /** The rules the controller publishes with the shared desired-state version; it advances the version once at each controller start (R-CFG-12, D-313). */
    @Produces
    @Singleton
    RulesDistribution rulesDistribution(RulesFile file, StateStore store) {
        return new RulesDistribution(file, store);
    }

    /** The desired state that the proxies poll, with a version for each change (R-PRX-117). */
    @Produces
    @Singleton
    DesiredStates desiredStates(StateStore store, ProxyMembership membership, RulesDistribution rules, Clock clock,
            @ConfigProperty(name = "quarkus.application.version") String version) {
        return new DesiredStates(store, membership, rules, version, clock);
    }

    /** The barrier that makes every known proxy apply the freeze before a cluster records (R-CAP-23). */
    @Produces
    @Singleton
    CaptureBarrier captureBarrier(StateStore store, ProxyMembership membership, RulesDistribution rules, RulesFile file, RoutingDecisions decisions,
            Clock clock) {
        return new CaptureBarrier(store, membership, rules::rulesRevision, () -> file.current().map(RulesFile.Loaded::sha256).orElse(null), decisions::passQueued,
                decisions::commitCapture, clock);
    }

    /** The status of the known proxies, with what the capture barrier, the return barrier and the closing step wait for (R-STA-38). */
    @Produces
    @Singleton
    ControllerStatus controllerStatus(StateStore store, ProxyMembership membership, CutoverRun cutover, CaptureBarrier barrier, RulesFile file, Clock clock) {
        return new ControllerStatus(store, membership, () -> file.current().map(RulesFile.Loaded::sha256).orElse(null), barrier::blockers, barrier::releaseWarnings,
                state -> state.closing(clock.instant()) ? cutover.coordination().proxiesWaiting(state, Routing.defaultCluster(state.mode()).peer()) : List.of(), true);
    }
}
