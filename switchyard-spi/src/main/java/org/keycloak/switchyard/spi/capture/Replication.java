// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.util.List;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import jakarta.persistence.EntityManager;
import org.jboss.logging.Logger;
import org.keycloak.common.Version;
import org.keycloak.common.util.Time;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.models.AbstractKeycloakTransaction;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.SwitchyardConfig;
import org.keycloak.switchyard.spi.store.DispatchStore;

/**
 * The node's replication: the writer capture that records each protected transaction's obligations, the live dispatch of the proxy route after
 * the commit, and the delivery that sends what is due on either route, with the recovery of groups that a controller queue no longer settles
 * (C-3, R-SPI-10, R-SPI-101, R-SPI-102, R-SPI-107, R-SPI-118).
 */
public final class Replication implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(Replication.class);
    static final int CLAIM_LIMIT = 16;
    static final int RECOVERY_PAGE = 100;
    private static final String BOUND = Replication.class.getName() + ".bound";

    private final WriterCapture writer;
    private final GroupDispatch dispatch;
    private final QueueRecovery queue;
    private volatile DirectDelivery delivery;
    private volatile Tracer tracer;

    private Replication(KeycloakSessionFactory factory, Dispatcher dispatcher, WriterCapture writer, Runnable reportNow) {
        this.writer = writer;
        SwitchyardConfig config = dispatcher.config();
        ClusterName source = config.cluster();
        CaptureSwitch capture = dispatcher.capture();
        GroupDispatch.Transactions transactions = KeycloakDispatch.transactions(factory);
        this.queue = new QueueRecovery(source, () -> epoch(capture.view()), transactions, Time::currentTimeMillis,
                RECOVERY_PAGE, reportNow, this::wake);
        GroupDispatch.Settings settings = new GroupDispatch.Settings(source, Version.VERSION, config.directApplyWindow().toMillis(),
                Dispatcher.DIRECT_APPLY_FENCE_MARGIN.toMillis(), CLAIM_LIMIT, config.outboxMaxRetryTime().toMillis(),
                config.captureRefreshInterval().toMillis(),
                GroupDispatch.Budget.live(config.dispatchTimeout()), GroupDispatch.Budget.relay(config.outboxSendTimeout()));
        this.dispatch = new GroupDispatch(settings, dispatcher.cipher(), capture::view, queue, dispatcher::readySince, transactions,
                (realmId, users, sessions, deadlineMillis, work) -> {
                    try (KeycloakSession origin = factory.create()) {
                        return KeycloakDispatch.guarded(dispatcher.guard(), origin, Time::currentTimeMillis).run(realmId, users, sessions, deadlineMillis,
                                work);
                    }
                }, (origin, route, batch, deadline, timeoutMillis, expectedQueue, traceparents) -> {
                    if (origin != GroupDispatch.Origin.RELAY) {
                        return dispatcher.attempt(origin, route, batch, deadline, timeoutMillis, expectedQueue);
                    }
                    // R-TRC-9: a relay send starts a trace of its own, linked to the requests that wrote its obligations
                    Tracer relayTracer = tracer;
                    if (relayTracer == null) {
                        relayTracer = tracer = Tracing.tracer(factory);
                    }
                    Span span = Tracing.startRelay(relayTracer, traceparents);
                    try (Scope ignored = span.makeCurrent()) {
                        return dispatcher.attempt(origin, route, batch, deadline, timeoutMillis, expectedQueue);
                    } finally {
                        span.end();
                    }
                }, Time::currentTimeMillis, point -> {
                }, capture::initiating, dispatcher.obligations());
    }

    /** Starts the delivery and binds the writer capture's signals to it; {@code reportNow} asks for a node report soon. */
    public static Replication start(KeycloakSessionFactory factory, Dispatcher dispatcher, WriterCapture writer, Runnable reportNow) {
        Replication replication = new Replication(factory, dispatcher, writer, reportNow);
        ClusterName source = dispatcher.config().cluster();
        replication.delivery = DirectDelivery.start(DirectDelivery.Settings.defaults(), (start, limit) -> {
            String epoch = epoch(dispatcher.capture().view());
            if (epoch == null) {
                return List.of();
            }
            return KeycloakModelUtils.runJobInTransactionWithResult(factory, session -> {
                EntityManager em = session.getProvider(JpaConnectionProvider.class).getEntityManager();
                return DispatchStore.candidates(em, source, epoch, start, Time.currentTimeMillis(), limit);
            });
        }, group -> replication.dispatch.attempt(group, GroupDispatch.Origin.RELAY), "switchyard-delivery");
        writer.onCommitted(replication::wake);
        // R-SPI-126: what waited for the other cluster goes once a check finds it ready
        dispatcher.peer().onReady(replication::wake);
        writer.onProxyRecording(replication::bind);
        return replication;
    }

    /** The recovery of groups that a controller queue accepted, which the node report polls and answers. */
    public QueueRecovery queue() {
        return queue;
    }

    /**
     * Sends the groups that the session's transactions committed on the proxy route, one live attempt each, on the writer's thread after the
     * commit; whatever an attempt leaves is the delivery's once its grace period has passed (C-3).
     */
    public void live(KeycloakSession session) {
        for (String group : WriterCapture.takeCommitted(session)) {
            // R-TRC-1: a child of the span of the request that committed the change
            Span span = Tracing.startDispatch(session);
            try (Scope ignored = span.makeCurrent()) {
                dispatch.attempt(group, GroupDispatch.Origin.LIVE);
            } catch (RuntimeException e) {
                LOG.warnf("The live dispatch of group %s failed, the delivery sends it later: %s", group, e.toString());
            } finally {
                span.end();
            }
        }
    }

    // D-62: the session provider's after-completion step runs before Switchyard's; a transaction that starts to record while it commits is sent
    // when its Keycloak session closes (D-184)
    private void bind(KeycloakSession session) {
        if (session.getAttribute(BOUND) != null) {
            return;
        }
        session.setAttribute(BOUND, Boolean.TRUE);
        session.getProvider(EventListenerProvider.class, Switchyard.PROVIDER_ID);
        try {
            session.sessions();
            session.getTransactionManager().enlistAfterCompletion(new AbstractKeycloakTransaction() {
                @Override
                protected void commitImpl() {
                    live(session);
                }

                @Override
                protected void rollbackImpl() {
                    WriterCapture.takeCommitted(session);
                }
            });
        } catch (RuntimeException e) {
            LOG.debugf("The transaction is completing, its groups are sent when the session closes: %s", e.toString());
        }
    }

    private void wake() {
        DirectDelivery current = delivery;
        if (current != null) {
            current.signal();
        }
    }

    private static String epoch(CaptureRecord view) {
        return view != null && view.state() == CaptureState.RECORDING ? view.recordingEpoch() : null;
    }

    @Override
    public void close() {
        writer.onCommitted(() -> {
        });
        writer.onProxyRecording(session -> {
        });
        DirectDelivery current = delivery;
        if (current != null) {
            current.close();
        }
    }
}
