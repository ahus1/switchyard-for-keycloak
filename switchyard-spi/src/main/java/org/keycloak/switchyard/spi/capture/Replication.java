// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;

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
import org.keycloak.models.RealmModel;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.SwitchyardConfig;
import org.keycloak.switchyard.spi.store.DispatchStore;
import org.keycloak.switchyard.spi.store.ReleaseStore;

/**
 * The node's replication: the writer capture that records each protected transaction's obligations, the live dispatch of the proxy route after
 * the commit, and the delivery that sends what is due on either route, with the recovery of groups that a controller queue no longer settles
 * (C-3, R-SPI-10, R-SPI-101, R-SPI-102, R-SPI-107, R-SPI-118), and the releases of retired obligations once per capture refresh interval
 * (R-SPI-125).
 */
public final class Replication implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(Replication.class);
    static final int CLAIM_LIMIT = 16;
    static final int RECOVERY_PAGE = 100;
    private static final String BOUND = Replication.class.getName() + ".bound";

    private final Dispatcher dispatcher;
    private final WriterCapture writer;
    private final GroupDispatch dispatch;
    private final QueueRecovery queue;
    private final ScheduledExecutorService releasing;
    private volatile DirectDelivery delivery;
    private volatile Tracer tracer;

    private Replication(KeycloakSessionFactory factory, Dispatcher dispatcher, WriterCapture writer, Runnable reportNow) {
        this.dispatcher = dispatcher;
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
        long sendTimeout = config.outboxSendTimeout().toMillis();
        Releases releases = new Releases(source, capture::view, releaseStore(factory, source, dispatcher), (route, release) -> dispatcher.release(route, release,
                sendTimeout), Time::currentTimeMillis, sendTimeout, dispatcher::releasing);
        long interval = Math.max(1, config.captureRefreshInterval().toMillis());
        this.releasing = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "switchyard-releases");
            thread.setDaemon(true);
            return thread;
        });
        releasing.scheduleWithFixedDelay(() -> {
            try {
                releases.run();
            } catch (RuntimeException e) {
                LOG.warnf("The releases of retired obligations failed, they go again in %d ms: %s", interval, e.toString());
            }
        }, interval, interval, TimeUnit.MILLISECONDS);
    }

    private static Releases.Store releaseStore(KeycloakSessionFactory factory, ClusterName source, Dispatcher dispatcher) {
        return new Releases.Store() {
            @Override
            public List<String> dueRealms(String epoch, long now) {
                return KeycloakModelUtils.runJobInTransactionWithResult(factory, session -> ReleaseStore.dueRealms(em(session), source, epoch, now));
            }

            @Override
            public Releases.Claimed claim(String epoch, String realmId, long now, long holdUntil, int limit) {
                return KeycloakModelUtils.runJobInTransactionWithResult(factory, session -> {
                    RealmModel realm = session.realms().getRealm(realmId);
                    if (realm == null) {
                        ReleaseStore.dropRealm(em(session), source, epoch, realmId);
                        return null;
                    }
                    return new Releases.Claimed(realm.getName(), ReleaseStore.claim(em(session), source, epoch, realmId, now, holdUntil, limit));
                });
            }

            @Override
            public void acknowledged(List<String> obligationIds) {
                KeycloakModelUtils.runJobInTransaction(factory, session -> ReleaseStore.acknowledged(em(session), obligationIds));
                dispatcher.metrics().released(obligationIds.size());
            }

            @Override
            public void failed(List<String> obligationIds, long dueAt) {
                KeycloakModelUtils.runJobInTransaction(factory, session -> ReleaseStore.failed(em(session), obligationIds, dueAt));
            }
        };
    }

    private static EntityManager em(KeycloakSession session) {
        return session.getProvider(JpaConnectionProvider.class).getEntityManager();
    }

    /** Starts the delivery and binds the writer capture's signals to it; {@code reportNow} asks for a node report soon. */
    public static Replication start(KeycloakSessionFactory factory, Dispatcher dispatcher, WriterCapture writer, Runnable reportNow) {
        Replication replication = new Replication(factory, dispatcher, writer, reportNow);
        ClusterName source = dispatcher.config().cluster();
        replication.delivery = DirectDelivery.start(DirectDelivery.Settings.defaults(), candidates(dispatcher.capture()::view, dispatcher::sending,
                (epoch, start, limit) -> KeycloakModelUtils.runJobInTransactionWithResult(factory, session -> {
                    EntityManager em = session.getProvider(JpaConnectionProvider.class).getEntityManager();
                    return DispatchStore.candidates(em, source, epoch, start, Time.currentTimeMillis(), limit);
                })), group -> replication.dispatch.attempt(group, GroupDispatch.Origin.RELAY), "switchyard-delivery");
        writer.onCommitted(replication::wake);
        // R-SPI-126: what waited for the other cluster goes once a check finds it ready
        dispatcher.peer().onReady(replication::wake);
        dispatcher.controller().onReady(replication::wake);
        writer.onProxyRecording(replication::bind);
        return replication;
    }

    /** Reads the due groups of an epoch from {@code start}, at most {@code limit}. */
    @FunctionalInterface
    interface EpochCandidates {
        List<DispatchStore.Candidate> page(String epoch, int start, int limit);
    }

    /**
     * The delivery's candidates: none while the node does not record, and none read while the controller's queue refuses on the proxy route, which
     * asks for a check instead; a check that finds room wakes the delivery (R-SPI-128).
     */
    static DirectDelivery.Candidates candidates(Supplier<CaptureRecord> view, Predicate<CaptureRoute> sending, EpochCandidates read) {
        return (start, limit) -> {
            CaptureRecord record = view.get();
            String epoch = epoch(record);
            if (epoch == null || record.route() == CaptureRoute.PROXY && !sending.test(CaptureRoute.PROXY)) {
                return List.of();
            }
            return read.page(epoch, start, limit);
        };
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
        List<String> committed = WriterCapture.takeCommitted(session);
        CaptureRecord view = dispatcher.capture().view();
        if (!committed.isEmpty() && view != null && view.route() == CaptureRoute.PROXY && !dispatcher.sending(CaptureRoute.PROXY)) {
            // R-SPI-128: the groups wait in the outbox, and the delivery sends them once a check finds room
            return;
        }
        for (String group : committed) {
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
        releasing.shutdownNow();
        DirectDelivery current = delivery;
        if (current != null) {
            current.close();
        }
    }
}
