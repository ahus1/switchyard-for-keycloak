// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.net.URI;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.arc.ClientProxy;
import io.quarkus.runtime.ShutdownDelayInitiatedEvent;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.runtime.shutdown.ShutdownConfig;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Destroyed;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.proxy.common.Role;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.freeze.OperatorRules;
import org.keycloak.switchyard.proxy.freeze.RulesDistribution;
import org.keycloak.switchyard.proxy.freeze.RulesFile;
import org.keycloak.switchyard.proxy.freeze.WriteGate;
import org.keycloak.switchyard.proxy.ingestion.CaptureMonitor;
import org.keycloak.switchyard.proxy.ingestion.EpochProof;
import org.keycloak.switchyard.proxy.ingestion.IngestionMetrics;
import org.keycloak.switchyard.proxy.queue.DeliveryWorker;
import org.keycloak.switchyard.proxy.queue.OutcomeCallbacks;
import org.keycloak.switchyard.proxy.queue.OutcomeLedger;
import org.keycloak.switchyard.proxy.queue.QueueMetrics;
import org.keycloak.switchyard.proxy.queue.SpillDirectory;
import org.keycloak.switchyard.proxy.routing.ControllerHoldCaller;
import org.keycloak.switchyard.proxy.routing.CutoverRun;
import org.keycloak.switchyard.proxy.routing.DesiredStates;
import org.keycloak.switchyard.proxy.routing.RequestHold;
import org.keycloak.switchyard.proxy.routing.RoutingDecisions;
import org.keycloak.switchyard.proxy.routing.RoutingMetrics;
import org.keycloak.switchyard.proxy.state.ControllerClient;
import org.keycloak.switchyard.proxy.state.ControllerMetrics;
import org.keycloak.switchyard.proxy.state.ProxyMembership;
import org.keycloak.switchyard.proxy.state.ProxyRoleMetrics;
import org.keycloak.switchyard.proxy.state.StateMetrics;
import org.keycloak.switchyard.proxy.state.StateStore;

/**
 * Starts the services of the process's one role and none of the other's (R-CFG-18, R-CFG-19).
 * The controller creates the state file, the spill directory, the queue, the rules distribution and the cutover; the proxy creates only its client of the controller.
 * A missing or invalid role never reaches this class, as the configuration cannot be read without it.
 */
@ApplicationScoped
class RoleStartup {

    private static final Logger LOG = Logger.getLogger(RoleStartup.class);
    private static final String UNCONFIRMED = "; verify this proxy is stopped, then report it as fenced if it remains active";

    @Inject
    SwitchyardConfig config;

    @ConfigProperty(name = "quarkus.application.version")
    String version;

    @Inject
    MeterRegistry registry;

    @Inject
    ShutdownConfig shutdownConfig;

    @ConfigProperty(name = "quarkus.shutdown.delay-enabled", defaultValue = "false")
    boolean shutdownDelayEnabled;

    final ShutdownBudget shutdownBudget = new ShutdownBudget(System::nanoTime);

    @Inject
    Instance<SpillDirectory> spill;
    @Inject
    Instance<StateStore> state;
    @Inject
    Instance<RulesFile> rulesFile;
    @Inject
    Instance<OperatorRules> operatorRules;
    @Inject
    Instance<RulesDistribution> distribution;
    @Inject
    Instance<DesiredStates> desiredStates;
    @Inject
    Instance<ProxyMembership> membership;
    @Inject
    Instance<DeliveryWorker> delivery;
    @Inject
    Instance<CaptureMonitor> captureMonitor;
    @Inject
    Instance<IngestionMetrics> ingestionMetrics;
    @Inject
    Instance<QueueMetrics> queueMetrics;
    @Inject
    Instance<OutcomeLedger> outcomeLedger;
    @Inject
    Instance<OutcomeCallbacks> outcomeCallbacks;
    @Inject
    Instance<StateMetrics> stateMetrics;
    @Inject
    Instance<CutoverRun> cutover;
    @Inject
    Instance<CaptureOperations> captureOperations;
    @Inject
    Instance<RoutingDecisions> routingDecisions;
    @Inject
    Instance<EpochProof> epochProof;
    @Inject
    Instance<AutomaticPreflight> automaticPreflight;
    @Inject
    Instance<LifecycleRecorder> lifecycle;
    @Inject
    Instance<WriteGate> gate;
    @Inject
    Instance<RequestHold> hold;
    @Inject
    Instance<RoutingMetrics> routingMetrics;
    @Inject
    Instance<ControllerClient> client;
    @Inject
    Instance<ControllerHoldCaller> holdCaller;
    @Inject
    ControllerShutdown controllerShutdown;

    /** The URL of the controller's regular listener, which the proxy role needs (R-CFG-1). */
    static URI controllerUrl(SwitchyardConfig config) {
        URI url = config.controller().url().orElseThrow(() -> new IllegalStateException("switchyard.controller.url is required for switchyard.role=proxy"));
        String scheme = url.getScheme();
        if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) || url.getHost() == null) {
            throw new IllegalStateException("switchyard.controller.url must be an http or https URL with a host, not " + url);
        }
        return url;
    }

    /** The backlog limit of a switch, which the controller role needs (R-PRX-162). */
    static long maxBacklog(SwitchyardConfig config) {
        long limit = config.drain().maxBacklog();
        if (limit < 0) {
            throw new IllegalStateException("switchyard.drain.max-backlog must be 0 or more, not " + limit);
        }
        return limit;
    }

    /** The identity of this proxy instance, which the proxy role needs (R-PRX-127). */
    static String instanceId(SwitchyardConfig config) {
        return config.instanceId().filter(id -> !id.isBlank())
                .orElseThrow(() -> new IllegalStateException("switchyard.instance-id is required for switchyard.role=proxy"));
    }

    void onStart(@Observes StartupEvent event) {
        switch (config.role()) {
            case CONTROLLER -> startController();
            case PROXY -> startProxy();
        }
    }

    /**
     * Runs on Quarkus' shutdown thread before the shutdown delay and never waits: the controller wakes its polls (R-PRX-145), and the proxy starts the shared clock of its
     * request wait and departure (R-PRX-147), which keeps polling and applying state meanwhile.
     */
    void onShutdownDelay(@Observes ShutdownDelayInitiatedEvent event) {
        if (config.role() == Role.CONTROLLER) {
            controllerShutdown.begin();
        } else {
            try {
                Duration delay = shutdownDelayEnabled && shutdownConfig.isDelayEnabled() ? shutdownConfig.delay().get() : Duration.ZERO;
                shutdownBudget.observe(delay, shutdownConfig.isTimeoutEnabled() ? shutdownConfig.timeout().get() : null);
            } catch (RuntimeException e) {
                LOG.warnf("Cannot read the shutdown delay and timeout, so the departure gets no time: %s", e.toString());
            }
        }
    }

    /** The completion line of the running role, which {@link #onShutdownComplete} logs once every service has closed (R-LOG-11). */
    static volatile String completion;

    // Runs before the services' own shutdown
    void onStop(@Observes @Priority(2000) ShutdownEvent event) {
        completion = completionLine(config.role(), config.role() == Role.PROXY ? instanceId(config) : null, version);
        switch (config.role()) {
            case CONTROLLER -> {
                LOG.infof("Shutting down the controller role, version %s", version);
                create(automaticPreflight).close();
                create(lifecycle).onStop();
            }
            case PROXY -> {
                Supplier<Duration> remaining = shutdownBudget.departure();
                LOG.infof("Shutting down the proxy role, instance %s, version %s; waiting up to %d ms of its shutdown timeout for the controller to record the departure",
                        instanceId(config), version, remaining.get().toMillis());
                ControllerClient controllerClient = create(client);
                depart(instanceId(config), remaining, controllerClient::depart, controllerClient::close);
            }
        }
    }

    /** Static, as the application context and this bean are gone when it runs. */
    static void onShutdownComplete(@Observes @Destroyed(ApplicationScoped.class) Object event) {
        String line = completion;
        if (line != null) {
            LOG.info(line);
        }
    }

    static String completionLine(Role role, String instance, String version) {
        return switch (role) {
            case CONTROLLER -> "Completed the graceful shutdown of the controller role, version %s".formatted(version);
            case PROXY -> "Completed the graceful shutdown of the proxy role, instance %s, version %s".formatted(instance, version);
        };
    }

    private void startController() {
        LOG.infof("Starting in the controller role, version %s", version);
        maxBacklog(config);
        create(spill);
        create(state).current();
        create(rulesFile);
        create(operatorRules);
        create(distribution);
        create(desiredStates);
        // a freed slot of the sending window lets the attempts of its direction claim delivery again (R-DLV-31)
        create(outcomeLedger).onSlotFreed(create(delivery)::wake);
        create(outcomeCallbacks);
        // Before the capture monitor, whose first tick may already turn a cluster ready
        create(automaticPreflight).start();
        create(captureMonitor);
        create(ingestionMetrics);
        create(queueMetrics);
        create(stateMetrics);
        ControllerMetrics.register(registry, create(membership));
        create(cutover).start();
        // before the capture operations, whose wake and sleep commit their routing decisions
        create(epochProof).follow();
        create(routingDecisions).start();
        create(captureOperations).start();
        create(lifecycle).onStart();
        create(gate).validate();
    }

    private void startProxy() {
        controllerUrl(config);
        instanceId(config);
        LOG.infof("Starting in the proxy role, instance %s, version %s, against the controller at %s", instanceId(config), version, controllerUrl(config));
        create(gate).validate();
        create(hold).remote(create(holdCaller));
        create(routingMetrics);
        ControllerClient controllerClient = create(client);
        ProxyRoleMetrics.register(registry, controllerClient::snapshot, controllerClient::connected, controllerClient::isolated);
        controllerClient.start();
    }

    /** Gets the bean and creates it now: a normal-scoped bean is otherwise created at its first call. */
    private static <T> T create(Instance<T> instance) {
        T bean = instance.get();
        if (bean instanceof ClientProxy proxy) {
            proxy.arc_contextualInstance();
        }
        return bean;
    }

    /**
     * Reports the departure within the time that {@code remaining} reports, the rest of the shared shutdown timeout, and waits for it no longer; without time it only closes the client.
     * The client ends its own attempts at the same moment, so the wait here is a backstop that closes it when the client does not answer.
     * Everything asks the same source, so time spent in setup or in the call is not given back, and a confirmation that is processed after the time ran out counts as unconfirmed.
     * The departure call is assumed not to block.
     */
    static void depart(String instance, Supplier<Duration> remaining, Function<Supplier<Duration>, CompletableFuture<Boolean>> departure, Runnable close) {
        if (remaining.get().isZero()) {
            close.run();
            LOG.errorf("The departure of proxy %s was not reported: no time of the shutdown timeout remained after the wait for requests" + UNCONFIRMED, instance);
            return;
        }
        try {
            CompletableFuture<Boolean> result = departure.apply(remaining);
            boolean confirmed = result.get(remaining.get().toNanos(), TimeUnit.NANOSECONDS);
            if (confirmed && !remaining.get().isZero()) {
                LOG.infof("The controller recorded the departure of proxy %s", instance);
            } else {
                LOG.errorf("The controller did not confirm the departure of proxy %s" + UNCONFIRMED, instance);
            }
        } catch (Exception e) {
            close.run();
            LOG.errorf("The controller did not confirm the departure of proxy %s: %s" + UNCONFIRMED, instance, e.toString());
        }
    }
}
