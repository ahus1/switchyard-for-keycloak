// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import io.micrometer.core.instrument.Metrics;
import org.jboss.logging.Logger;
import org.keycloak.Config;
import org.keycloak.cluster.ClusterProvider;
import org.keycloak.common.util.Time;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.events.Event;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.events.EventListenerProviderFactory;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.provider.Provider;
import org.keycloak.switchyard.spi.capture.Applying;
import org.keycloak.switchyard.spi.capture.CaptureSwitch;
import org.keycloak.switchyard.spi.capture.Dispatcher;
import org.keycloak.switchyard.spi.capture.NodeReporter;
import org.keycloak.switchyard.spi.capture.Replication;
import org.keycloak.switchyard.spi.capture.WriterCapture;
import org.keycloak.switchyard.spi.capture.WriterRowListener;
import org.keycloak.switchyard.spi.store.Cycles;
import org.keycloak.timer.TimerProvider;

/**
 * The {@code switchyard} event listener, global for all realms; it also holds the configuration that the apply endpoint uses (R-CFG-3, R-CFG-6).
 */
public final class SwitchyardEventListenerProviderFactory implements EventListenerProviderFactory {

    private static final Logger LOG = Logger.getLogger(SwitchyardEventListenerProviderFactory.class);

    private Optional<SwitchyardConfig> config = Optional.empty();
    private Dispatcher dispatcher;
    private NodeReporter reporter;
    private WriterCapture writer;
    private volatile Replication replication;
    private TimerProvider timer;
    private final AtomicBoolean closing = new AtomicBoolean();
    private volatile boolean cleanMore;

    @Override
    public void init(Config.Scope scope) {
        config = SwitchyardConfig.read(scope);
        dispatcher = config.map(Dispatcher::new).orElse(null);
        if (dispatcher != null) {
            CaptureSwitch capture = dispatcher.capture();
            // R-CFG-17: a proxy-route group waits for the direct apply window before the delivery takes it over
            writer = new WriterCapture(config.orElseThrow().cluster(), dispatcher.cipher(), capture::view, capture.drain(), dispatcher.obligations(), Time::currentTimeMillis,
                    config.orElseThrow().directApplyWindow().toMillis());
        }
    }

    public Optional<SwitchyardConfig> config() {
        return config;
    }

    /** The node's dispatcher, which the resync endpoint shares for its guard (R-RSY-2); empty without a configuration. */
    public Optional<Dispatcher> dispatcher() {
        return Optional.ofNullable(dispatcher);
    }

    /** The node's writer capture, which the wrapped providers hand their writes to (R-SPI-101); empty without a configuration. */
    public Optional<WriterCapture> writer() {
        return Optional.ofNullable(writer);
    }

    @Override
    public EventListenerProvider create(KeycloakSession session) {
        // D-369: events add no obligations; the listener only sends the groups of a transaction that committed while it closed (D-184)
        return new EventListenerProvider() {
            @Override
            public void onEvent(Event event) {
            }

            @Override
            public void onEvent(AdminEvent event, boolean includeRepresentation) {
            }

            @Override
            public void close() {
                Applying.closed(session);
                Replication current = replication;
                if (current != null) {
                    current.live(session);
                }
            }
        };
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
        if (dispatcher != null) {
            LOG.infof("Starting Switchyard extension %s on %s", Switchyard.VERSION, config.orElseThrow().cluster());
            dispatcher.metrics(SwitchyardMetrics.of(Metrics.globalRegistry));
            writer.metrics(dispatcher.metrics());
            // R-SPI-105: before apply accepts a batch and before the node reads its state
            Cycles.isolate(factory, config.orElseThrow().cluster());
            cleanMore = Cycles.clean(factory);
            reporter = new NodeReporter(factory, dispatcher);
            startCapture(factory, dispatcher.capture(), reporter);
            // R-SPI-101, R-SPI-108: every row write of Keycloak's persistence unit
            KeycloakModelUtils.runJobInTransaction(factory, session -> WriterRowListener.register(
                    session.getProvider(JpaConnectionProvider.class).getEntityManager().getEntityManagerFactory(), writer));
            // R-CAP-31: bootstrap writes run outside the drain
            factory.register(dispatcher.capture().drain().bootstrapListener());
            replication = Replication.start(factory, dispatcher, writer, reporter::trigger);
            reporter.queue(replication.queue());
            dispatcher.queue(replication.queue());
        }
    }

    // R-CAP-2, D-74, D-75: read before Keycloak serves requests, on the notification of another node, and every refresh interval;
    // R-CAP-12: report the node to the proxy at the same times and after each change
    private void startCapture(KeycloakSessionFactory factory, CaptureSwitch capture, NodeReporter reporter) {
        KeycloakModelUtils.runJobInTransaction(factory, capture::read);
        capture.onChange(reporter::trigger);
        reporter.trigger();
        Runnable reread = () -> {
            if (closing.get()) {
                return;
            }
            try {
                KeycloakModelUtils.runJobInTransaction(factory, capture::read);
            } catch (RuntimeException e) {
                LOG.warnf("Cannot read the Switchyard state: %s", e.toString());
            }
            // R-MET-27: the counts of the cluster's recorded obligations, every refresh interval, also while the node sleeps
            try {
                dispatcher.metrics().outboxSummary(KeycloakModelUtils.runJobInTransactionWithResult(factory, capture::summary));
            } catch (RuntimeException e) {
                LOG.warnf("Cannot read the counts of the recorded obligations for their metrics: %s", e.toString());
            }
            reporter.trigger();
            if (cleanMore) {
                cleanMore = Cycles.clean(factory);
            }
        };
        timer = KeycloakModelUtils.runJobInTransactionWithResult(factory, session -> {
            session.getProvider(ClusterProvider.class).registerListener(CaptureSwitch.TASK_KEY, event -> reread.run());
            TimerProvider provider = session.getProvider(TimerProvider.class);
            provider.schedule(reread, capture.refreshIntervalMillis(), CaptureSwitch.TASK_KEY);
            return provider;
        });
        LOG.infof("Switchyard on this node is %s", capture.report());
    }

    // R-CAP-2: the state is read in postInit, after the database has its schema
    @Override
    public Set<Class<? extends Provider>> dependsOn() {
        return Set.of(ClusterProvider.class, JpaConnectionProvider.class, TimerProvider.class);
    }

    // D-27: Keycloak sends every realm's user and admin events to a global listener, as the model events of D-20
    @Override
    public boolean isGlobal() {
        return true;
    }

    @Override
    public void close() {
        closing.set(true);
        if (dispatcher != null) {
            LOG.infof("Stopping Switchyard extension %s on %s", Switchyard.VERSION, config.orElseThrow().cluster());
        }
        if (timer != null) {
            try {
                timer.cancelTask(CaptureSwitch.TASK_KEY);
            } catch (RuntimeException e) {
                LOG.warnf("Cannot cancel Switchyard's timer tasks: %s", e.toString());
            }
        }
        Replication current = replication;
        if (current != null) {
            current.close();
        }
        if (reporter != null) {
            reporter.close();
        }
        if (dispatcher != null) {
            dispatcher.close();
        }
    }

    @Override
    public String getId() {
        return Switchyard.PROVIDER_ID;
    }
}
