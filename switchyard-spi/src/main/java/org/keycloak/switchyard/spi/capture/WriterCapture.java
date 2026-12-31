// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.hibernate.engine.spi.SharedSessionContractImplementor;
import org.hibernate.engine.spi.TransactionCompletionCallbacks;
import org.jboss.logging.Logger;
import org.keycloak.common.Version;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.FederatedUserUpsert;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.common.SingleUseRemove;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.TokenRevoke;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserUpsert;
import org.keycloak.switchyard.spi.ItemCipher;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.SwitchyardMetrics;
import org.keycloak.switchyard.spi.apply.Settling;
import org.keycloak.switchyard.spi.outbox.OutboxEntries;
import org.keycloak.switchyard.spi.outbox.OwnerKeys;
import org.keycloak.switchyard.spi.store.DispatchStore;
import org.keycloak.switchyard.spi.store.KeyStripes;
import org.keycloak.utils.KeycloakSessionUtil;

/**
 * Records the obligations of a protected transaction in the transaction that writes its rows, as one original group bound to the epoch that
 * the transaction read when it first captured (R-SPI-101, D-369).
 * A user or a session is an obligation that names it, read again when sent; any other item is sealed before it is stored (R-SPI-114).
 * The obligations are inserted from Hibernate's before-completion callback, after Keycloak's last flush and on the writer's connection, so
 * they commit or roll back with the rows; a failure fails the commit (R-SPI-108).
 * A single-use write survives the rollback of its transaction in the cache, so after a rollback it is recorded in a transaction of its own
 * (R-SPI-44).
 */
public final class WriterCapture {

    /** Seals one payload of a group, as {@link ItemCipher#seal} does. */
    @FunctionalInterface
    public interface Sealer {
        SwitchyardItem seal(String realmName, String recordingEpoch, String obligationId, UUID groupId, SwitchyardPayload payload);
    }

    /** The header fields that the authenticated data of a sealed item binds, stored next to it so the relay can open it (R-SPI-75). */
    public record SealedHeader(int schemaVersion, String realm, String sourceVersion, String keyId, long capturedAt, String traceparent) {
    }

    private static final Logger LOG = Logger.getLogger(WriterCapture.class);
    private static final String COMMITTED = WriterCapture.class.getName() + ".committed";
    private static final ObjectMapper MAPPER = new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL);

    private final ClusterName source;
    private final String keyId;
    private final Sealer sealer;
    private final Supplier<CaptureRecord> view;
    private final RecordingDrain drain;
    private final ObligationCounter counter;
    private final LongSupplier clock;
    private final long proxyGraceMillis;
    private final Map<SharedSessionContractImplementor, Collector> collectors = Collections.synchronizedMap(new IdentityHashMap<>());
    private volatile Runnable committed = () -> {
    };
    private volatile Consumer<KeycloakSession> proxyBinding = session -> {
    };
    private volatile SwitchyardMetrics metrics = SwitchyardMetrics.NONE;

    public WriterCapture(ClusterName source, ItemCipher cipher, Supplier<CaptureRecord> view, RecordingDrain drain, ObligationCounter counter,
            LongSupplier clock, long proxyGraceMillis) {
        this(source, cipher.keyId(), (realm, epoch, obligationId, groupId, payload) -> cipher.seal(SwitchyardBatch.SCHEMA_VERSION, realm,
                Version.VERSION, epoch, obligationId, groupId, payload), view, drain, counter, clock, proxyGraceMillis);
    }

    /**
     * @param proxyGraceMillis how long after its commit the work of the proxy route waits for its live dispatch before the relay may send it;
     *                         the work of the direct route is due at once
     */
    public WriterCapture(ClusterName source, String keyId, Sealer sealer, Supplier<CaptureRecord> view, RecordingDrain drain, ObligationCounter counter,
            LongSupplier clock, long proxyGraceMillis) {
        this.counter = counter;
        this.source = source;
        this.keyId = keyId;
        this.sealer = sealer;
        this.view = view;
        this.drain = drain;
        this.clock = clock;
        this.proxyGraceMillis = proxyGraceMillis;
    }

    /**
     * Signals {@code committed} after a transaction on the direct route commits recorded work, on the writer's thread; it must return at once
     * and never wait for a lock, a worker or a peer (R-SPI-118).
     */
    public void onCommitted(Runnable committed) {
        this.committed = committed;
    }

    /** Set once in the listener factory's {@code postInit}, when Keycloak's registry is in place (D-215). */
    public void metrics(SwitchyardMetrics metrics) {
        this.metrics = metrics;
    }

    /**
     * Binds the live dispatch of the proxy route to the Keycloak session of a transaction that starts to record on it, before that transaction
     * commits; once it commits, {@link #takeCommitted} returns its groups (C-3, R-SPI-10).
     */
    public void onProxyRecording(Consumer<KeycloakSession> binding) {
        this.proxyBinding = binding;
    }

    /** Removes and returns the groups that the session's transactions committed on the proxy route, in the order of their commits. */
    @SuppressWarnings("unchecked")
    public static List<String> takeCommitted(KeycloakSession session) {
        List<String> committed = (List<String>) session.getAttribute(COMMITTED);
        if (committed == null) {
            return List.of();
        }
        session.removeAttribute(COMMITTED);
        return committed;
    }

    /** A user whose rows the transaction wrote; the realm is looked up when unknown. */
    public void user(KeycloakSession session, String realmId, String userId) {
        if (userId != null && !mirrored(session)) {
            collector(source(session), session).snapshot(UserUpsert.TYPE, realmId, userId, null, null);
        }
    }

    /** A user of a federation whose federated storage the transaction wrote. */
    public void federatedUser(KeycloakSession session, String realmId, String userId) {
        if (userId != null && !mirrored(session)) {
            collector(source(session), session).snapshot(FederatedUserUpsert.TYPE, realmId, userId, null, null);
        }
    }

    /** A removed user, whose removal is terminal and replaces the snapshot of the user in the same transaction. */
    public void userRemoved(KeycloakSession session, String realmId, String userId) {
        if (userId != null && !mirrored(session)) {
            Collector collector = collector(source(session), session);
            collector.removed.add(userId);
            collector.sealed(realmId, new UserDelete(userId), false);
        }
    }

    /**
     * A user or client session row that the transaction inserted, updated or deleted, including a timestamp-only update; the user of a client
     * session is looked up when unknown, and a session absent when sent becomes a logout (D-369).
     */
    public void sessionRow(SharedSessionContractImplementor source, String realmId, String userId, String sessionId, boolean offline) {
        if (sessionId != null && !mirrored(null)) {
            collector(source, null).snapshot(SessionSync.TYPE, realmId, userId, sessionId, offline);
        }
    }

    /**
     * A user session row that the transaction deleted, whose logout is sealed and replaces the snapshot of the session in the same transaction,
     * as an apply of the other cluster's change can create the session again before the send would read it (D-380).
     */
    public void sessionRemoved(SharedSessionContractImplementor source, String realmId, String userId, String sessionId, boolean offline) {
        if (sessionId != null && !mirrored(null)) {
            Collector collector = collector(source, null);
            collector.loggedOut.add(sessionId + "|" + offline);
            collector.sealed(realmId, new SessionLogout(sessionId, userId, offline ? Boolean.TRUE : null), false);
        }
    }

    /** A session that an administrator's resync names, read again when sent, so a session gone by then is sent as its logout (R-RSY-1). */
    public void session(KeycloakSession session, String realmId, String userId, String sessionId, boolean offline) {
        if (sessionId != null && !mirrored(session)) {
            collector(source(session), session).snapshot(SessionSync.TYPE, realmId, userId, sessionId, offline);
        }
    }

    /** The sessions of a bulk refresh of their timestamps, which raises no row events. */
    public void sessionsRefreshed(KeycloakSession session, String realmId, Iterable<String> sessionIds, boolean offline) {
        if (mirrored(session)) {
            return;
        }
        Collector collector = collector(source(session), session);
        for (String sessionId : sessionIds) {
            collector.snapshot(SessionSync.TYPE, realmId, null, sessionId, offline);
        }
    }

    /** An item that cannot be read again, sealed before it is stored, such as a stored event or a revoked token. */
    public void sealed(KeycloakSession session, String realmId, SwitchyardPayload payload) {
        if (!mirrored(session)) {
            collector(source(session), session).sealed(realmId, payload, false);
        }
    }

    /** A sealed item that the writer's own row event names, such as a stored event inserted in a nested transaction. */
    public void sealed(SharedSessionContractImplementor source, String realmId, SwitchyardPayload payload) {
        if (!mirrored(null)) {
            collector(source, null).sealed(realmId, payload, false);
        }
    }

    /** A single-use write, which Keycloak applies to its cache at once and does not roll back (R-SPI-44). */
    public void singleUse(KeycloakSession session, String realmId, SwitchyardPayload payload) {
        if (!(payload instanceof SingleUsePut || payload instanceof SingleUseRemove || payload instanceof TokenRevoke)) {
            throw new IllegalArgumentException("not a single-use write: " + SwitchyardItem.typeOf(payload));
        }
        if (!mirrored(session)) {
            Collector collector = collector(source(session), session);
            collector.factory = session.getKeycloakSessionFactory();
            collector.sealed(realmId, payload, true);
        }
    }

    /**
     * Locks the stripe of a single-use key, given in its wire form, before Keycloak writes it to its cache, while recording: an apply of the
     * same key then waits for this transaction, or this transaction for the apply, so neither misses the other's write (D-390). It waits in
     * Keycloak's transaction until the commit.
     */
    public void lockKey(KeycloakSession session, String wireKey) {
        if (mirrored(session)) {
            return;
        }
        CaptureRecord current = view.get();
        if (current != null && current.state() == CaptureState.RECORDING) {
            KeyStripes.lock(session.getProvider(JpaConnectionProvider.class).getEntityManager(), List.of(wireKey), true);
        }
    }

    /**
     * Refuses the removal of every session of a realm while recording: it raises no row events, and the freeze already rejects the
     * administrator's sign-out of all sessions (R-SPI-119).
     */
    public void realmSessionsRemoved(KeycloakSession session) {
        if (mirrored(session)) {
            return;
        }
        CaptureRecord current = view.get();
        if (current != null && current.state() == CaptureState.RECORDING) {
            session.getTransactionManager().setRollbackOnly();
            throw new IllegalStateException("Switchyard refuses to remove all sessions of a realm while it records; sign out the users after the switch");
        }
    }

    /** The groups whose collection has not completed yet, for tests. */
    int open() {
        return collectors.size();
    }

    private static boolean mirrored(KeycloakSession session) {
        if (Applying.onThread()) {
            return true;
        }
        KeycloakSession current = session != null ? session : KeycloakSessionUtil.getKeycloakSession();
        return current != null && current.getAttribute(Switchyard.MIRROR_INBOUND_APPLY) != null;
    }

    private static SharedSessionContractImplementor source(KeycloakSession session) {
        return session.getProvider(JpaConnectionProvider.class).getEntityManager().unwrap(SharedSessionContractImplementor.class);
    }

    // R-CAP-31: the transaction enters the drain before it reads the view and leaves it once it records or completes
    Collector collector(SharedSessionContractImplementor source) {
        return collector(source, null);
    }

    // the row listeners name no Keycloak session, so the thread's current one owns the transaction
    private Collector collector(SharedSessionContractImplementor source, KeycloakSession session) {
        Collector existing = collectors.get(source);
        if (existing != null) {
            return existing;
        }
        RecordingDrain.Ticket ticket = drain.enter();
        try {
            CaptureRecord current = view.get();
            boolean recording = current != null && current.state() == CaptureState.RECORDING && current.recordingEpoch() != null;
            Collector collector = new Collector(ticket, recording ? current.recordingEpoch() : null, recording ? current.route() : null);
            ticket.decided(recording);
            collectors.put(source, collector);
            if (recording && current.route() == CaptureRoute.PROXY) {
                bindLive(collector, session != null ? session : KeycloakSessionUtil.getKeycloakSession());
            }
            TransactionCompletionCallbacks callbacks = source.getTransactionCompletionCallbacks();
            callbacks.registerCallback((TransactionCompletionCallbacks.BeforeCompletionCallback) s -> beforeCompletion(s, collector));
            callbacks.registerCallback((TransactionCompletionCallbacks.AfterCompletionCallback) (success, s) -> afterCompletion(success, s, collector));
            return collector;
        } catch (RuntimeException e) {
            collectors.remove(source);
            ticket.close();
            throw e;
        }
    }

    // without a binding the relay sends the work once its grace period has passed
    private void bindLive(Collector collector, KeycloakSession session) {
        if (session == null) {
            return;
        }
        try {
            proxyBinding.accept(session);
            collector.owner = session;
        } catch (RuntimeException e) {
            LOG.debugf("Cannot bind the live dispatch, the relay sends the work: %s", e.toString());
        }
    }

    private void beforeCompletion(SharedSessionContractImplementor source, Collector collector) {
        if (collector.epoch == null || collector.isEmpty()) {
            return;
        }
        EntityManager em = (EntityManager) source;
        long now = clock.getAsLong();
        List<DispatchStore.NewObligation> obligations = collector.obligations(em, false, now);
        if (obligations.isEmpty()) {
            return;
        }
        settle(em, collector, obligations, now);
        record(em, collector, obligations, now);
        em.flush();
        collector.recorded = true;
    }

    private void afterCompletion(boolean success, SharedSessionContractImplementor source, Collector collector) {
        collectors.remove(source);
        collector.ticket.close();
        if (success && collector.recorded) {
            counted(collector);
            signal(collector);
            if (collector.route == CaptureRoute.PROXY && collector.owner != null) {
                committed(collector.owner).addAll(collector.groups.values().stream().map(UUID::toString).toList());
            }
        }
        if (success || collector.epoch == null || collector.factory == null || !collector.hasSingleUse()) {
            return;
        }
        // R-SPI-44: the cache keeps the write, so it must reach the peer even though its transaction rolled back
        try {
            KeycloakModelUtils.runJobInTransaction(collector.factory, job -> {
                EntityManager em = job.getProvider(JpaConnectionProvider.class).getEntityManager();
                long now = clock.getAsLong();
                Collector survivors = collector.survivors();
                List<DispatchStore.NewObligation> obligations = survivors.obligations(em, true, now);
                settle(em, survivors, obligations, now);
                record(em, survivors, obligations, now);
                survivors.recorded = true;
                counted(survivors);
            });
            signal(collector);
        } catch (RuntimeException e) {
            LOG.errorf("Cannot record the single-use writes of a rolled-back transaction: %s; resync the affected keys", e.toString());
        }
    }

    // R-SPI-123: before the transaction's own obligations, which its ends, puts and snapshots follow and do not replace
    private void settle(EntityManager em, Collector collector, List<DispatchStore.NewObligation> obligations, long now) {
        Map<String, List<SwitchyardPayload>> byRealm = new LinkedHashMap<>();
        Map<String, List<DispatchStore.NewObligation>> snapshots = new LinkedHashMap<>();
        collector.sealed.forEach(item -> byRealm.computeIfAbsent(item.realmId(), k -> new ArrayList<>()).add(item.payload()));
        obligations.forEach(obligation -> {
            byRealm.computeIfAbsent(obligation.realmId(), k -> new ArrayList<>());
            snapshots.computeIfAbsent(obligation.realmId(), k -> new ArrayList<>()).add(obligation);
        });
        byRealm.forEach((realmId, items) -> collector.settled += Settling.atRecording(em, this.source, collector.epoch, realmId, items,
                snapshots.getOrDefault(realmId, List.of()), now));
    }

    // D-376: one group per realm, as the target applies each realm's batch in a transaction of its own
    private void record(EntityManager em, Collector collector, List<DispatchStore.NewObligation> obligations, long now) {
        Map<String, List<DispatchStore.NewObligation>> byRealm = new LinkedHashMap<>();
        for (DispatchStore.NewObligation obligation : obligations) {
            byRealm.computeIfAbsent(obligation.realmId(), k -> new ArrayList<>()).add(obligation);
        }
        obligations.forEach(obligation -> collector.types.merge(obligation.kind(), 1, Integer::sum));
        byRealm.forEach((realmId, members) -> DispatchStore.record(em, this.source, collector.epoch, collector.groupOf(realmId).toString(), members, now,
                dueAt(collector, now)));
    }

    // R-MET-3, R-MET-27, R-STA-45: what a committed transaction recorded, per wire type
    private void counted(Collector collector) {
        SwitchyardMetrics current = metrics;
        collector.types.forEach((type, count) -> current.items(type, CaptureState.RECORDING, count));
        int recorded = collector.types.values().stream().mapToInt(Integer::intValue).sum();
        current.outboxWritten(recorded);
        if (collector.settled > 0) {
            current.settled(SwitchyardMetrics.Settled.LOCAL, collector.settled);
        }
        counter.committed(collector.epoch, recorded);
    }

    private void signal(Collector collector) {
        if (collector.route != CaptureRoute.DIRECT) {
            return;
        }
        try {
            committed.run();
        } catch (RuntimeException e) {
            // the periodic scan finds the work without the signal
            LOG.warnf("Cannot signal the direct delivery: %s", e.toString());
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> committed(KeycloakSession session) {
        List<String> committed = (List<String>) session.getAttribute(COMMITTED);
        if (committed == null) {
            committed = new ArrayList<>();
            session.setAttribute(COMMITTED, committed);
        }
        return committed;
    }

    private long dueAt(Collector collector, long now) {
        return collector.route == CaptureRoute.DIRECT ? now : now + proxyGraceMillis;
    }

    private record Snapshot(String kind, String realmId, String userId, String sessionId, Boolean offline) {
    }

    private record Sealed(String realmId, SwitchyardPayload payload, boolean survivesRollback) {
    }

    final class Collector {

        private final RecordingDrain.Ticket ticket;
        private final String epoch;
        private final CaptureRoute route;
        private final Map<String, UUID> groups = new HashMap<>();
        private final Map<String, Snapshot> snapshots = new LinkedHashMap<>();
        private final List<Sealed> sealed = new ArrayList<>();
        private final Set<String> removed = new LinkedHashSet<>();
        private final Set<String> loggedOut = new HashSet<>();
        private final Map<String, Integer> types = new HashMap<>();
        private volatile KeycloakSessionFactory factory;
        private KeycloakSession owner;
        private boolean recorded;
        private int settled;

        private Collector(RecordingDrain.Ticket ticket, String epoch, CaptureRoute route) {
            this.ticket = ticket;
            this.epoch = epoch;
            this.route = route;
        }

        String epoch() {
            return epoch;
        }

        private UUID groupOf(String realmId) {
            return groups.computeIfAbsent(realmId, k -> UUID.randomUUID());
        }

        private void snapshot(String kind, String realmId, String userId, String sessionId, Boolean offline) {
            if (epoch == null) {
                return;
            }
            String key = sessionId == null ? kind + "|" + userId : kind + "|" + sessionId + "|" + offline;
            snapshots.merge(key, new Snapshot(kind, realmId, userId, sessionId, offline), (previous, next) -> new Snapshot(kind,
                    previous.realmId() != null ? previous.realmId() : next.realmId(), previous.userId() != null ? previous.userId() : next.userId(),
                    sessionId, offline));
        }

        private void sealed(String realmId, SwitchyardPayload payload, boolean survivesRollback) {
            if (epoch == null) {
                return;
            }
            if (realmId == null) {
                throw new IllegalArgumentException("a sealed item needs its realm: " + SwitchyardItem.typeOf(payload));
            }
            sealed.add(new Sealed(realmId, payload, survivesRollback));
        }

        private boolean isEmpty() {
            return snapshots.isEmpty() && sealed.isEmpty();
        }

        private boolean hasSingleUse() {
            return sealed.stream().anyMatch(Sealed::survivesRollback);
        }

        private Collector survivors() {
            Collector survivors = new Collector(ticket, epoch, route);
            sealed.stream().filter(Sealed::survivesRollback).forEach(survivors.sealed::add);
            return survivors;
        }

        // users before their sessions, then the sealed items in the order of their capture
        private List<DispatchStore.NewObligation> obligations(EntityManager em, boolean sealedOnly, long now) {
            List<DispatchStore.NewObligation> users = new ArrayList<>();
            List<DispatchStore.NewObligation> sessions = new ArrayList<>();
            // R-TRC-9: the request's trace, which the relay's span links to
            String traceparent = Tracing.traceparent();
            if (!sealedOnly) {
                for (Snapshot snapshot : snapshots.values()) {
                    Snapshot resolved = resolve(em, snapshot);
                    if (resolved == null || resolved.sessionId() == null && removed.contains(resolved.userId())
                            || resolved.sessionId() != null && loggedOut.contains(resolved.sessionId() + "|" + Boolean.TRUE.equals(resolved.offline()))) {
                        continue;
                    }
                    String obligationId = UUID.randomUUID().toString();
                    if (resolved.sessionId() == null) {
                        users.add(new DispatchStore.NewObligation(obligationId, resolved.realmId(), resolved.kind(), OwnerKeys.user(resolved.userId()), null,
                                json(new OutboxEntries.Snapshot(resolved.userId(), null, null, traceparent)), null));
                    } else {
                        sessions.add(new DispatchStore.NewObligation(obligationId, resolved.realmId(), resolved.kind(), OwnerKeys.session(resolved.sessionId()),
                                OwnerKeys.user(resolved.userId()), json(new OutboxEntries.Snapshot(resolved.userId(), resolved.sessionId(), resolved.offline(), traceparent)),
                                null));
                    }
                }
            }
            List<DispatchStore.NewObligation> all = new ArrayList<>(users);
            all.addAll(sessions);
            Map<String, String> realmNames = new HashMap<>();
            for (Sealed item : sealed) {
                String obligationId = UUID.randomUUID().toString();
                String realmName = realmNames.computeIfAbsent(item.realmId(), id -> realmName(em, id));
                SwitchyardItem sealedItem = sealer.seal(realmName, epoch, obligationId, groupOf(item.realmId()), item.payload());
                OutboxEntries.Owner owner = OutboxEntries.owner(item.payload());
                all.add(new DispatchStore.NewObligation(obligationId, item.realmId(), sealedItem.type(), owner.key(), owner.container(), json(sealedItem),
                        json(new SealedHeader(SwitchyardBatch.SCHEMA_VERSION, realmName, Version.VERSION, keyId, now, traceparent))));
            }
            return all;
        }
    }

    // a client session's row does not name its user, and a provider's write may not name the realm
    private static Snapshot resolve(EntityManager em, Snapshot snapshot) {
        if (snapshot.realmId() != null && snapshot.userId() != null) {
            return snapshot;
        }
        if (snapshot.sessionId() != null) {
            List<Object[]> rows = em.createQuery("SELECT s.userId, s.realmId FROM PersistentUserSessionEntity s WHERE s.userSessionId = :id"
                    + " AND s.offline = :offline", Object[].class)
                    .setParameter("id", snapshot.sessionId()).setParameter("offline", Boolean.TRUE.equals(snapshot.offline()) ? "1" : "0")
                    .getResultList();
            // the session's own row event names its user if this transaction removed it; else nothing of it is left to send
            return rows.isEmpty() ? null : new Snapshot(snapshot.kind(), (String) rows.get(0)[1], (String) rows.get(0)[0], snapshot.sessionId(),
                    snapshot.offline());
        }
        List<String> realms = em.createQuery("SELECT u.realmId FROM UserEntity u WHERE u.id = :id", String.class)
                .setParameter("id", snapshot.userId()).getResultList();
        return realms.isEmpty() ? null : new Snapshot(snapshot.kind(), realms.get(0), snapshot.userId(), null, null);
    }

    private static String realmName(EntityManager em, String realmId) {
        List<String> names = em.createQuery("SELECT r.name FROM RealmEntity r WHERE r.id = :id", String.class).setParameter("id", realmId).getResultList();
        if (names.isEmpty()) {
            throw new IllegalStateException("no realm " + realmId + " for a sealed item");
        }
        return names.get(0);
    }

    private static String json(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
