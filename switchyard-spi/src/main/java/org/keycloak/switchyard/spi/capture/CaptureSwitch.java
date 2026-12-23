// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.util.Objects;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.LongSupplier;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jboss.logging.Logger;
import org.keycloak.cluster.ClusterProvider;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.AbstractKeycloakTransaction;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.cache.infinispan.ClearCacheEvent;
import org.keycloak.storage.configuration.ServerConfigStorageProvider;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureReport;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.spi.SwitchyardConfig;
import org.keycloak.switchyard.spi.outbox.Outbox;
import org.keycloak.switchyard.spi.store.StateStore;

/**
 * The node's capture state, which its cluster shares as a capture record in {@code SERVER_CONFIG} (R-CAP-1 … R-CAP-5, D-74, D-75).
 */
public final class CaptureSwitch {

    /** The key of the capture record in {@code SERVER_CONFIG}. */
    public static final String KEY = "switchyard.capture";
    /** The task key of the cluster notification that makes the other nodes read the record again (D-74). */
    public static final String TASK_KEY = "switchyard-capture";

    private static final Logger LOG = Logger.getLogger(CaptureSwitch.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ClusterName cluster;
    private final long refreshIntervalMillis;
    private final LongSupplier clock;
    private final Outbox outbox;
    private final RecordingDrain drain;
    private final ReentrantReadWriteLock directGate = new ReentrantReadWriteLock();
    // null while the node sleeps without a committed generation: the database has no record, or a SLEEPING record of an earlier release
    // (R-CAP-1, R-CAP-4); a sleeping state from SWITCHYARD_STATE keeps its generation and destination (R-CAP-30)
    private volatile CaptureRecord record;
    private volatile boolean recording;
    private volatile Runnable onChange = () -> {
    };

    CaptureSwitch(SwitchyardConfig config, LongSupplier clock, Outbox outbox) {
        this.cluster = config.cluster();
        this.refreshIntervalMillis = config.captureRefreshInterval().toMillis();
        this.clock = clock;
        this.outbox = outbox;
        this.drain = new RecordingDrain(clock);
    }

    /** The node's transactions that might not record, which hold back its confirmation of recording (R-CAP-31). */
    public RecordingDrain drain() {
        return drain;
    }

    /**
     * Reads the state in {@code SWITCHYARD_STATE} in the session's transaction, as inherited by a clone, without adding a marker or epoch
     * the database does not hold (R-CAP-27); a failed read logs a {@code WARN} and keeps the previous state.
     * Staged until T-432 replaces {@link #read(KeycloakSession)} with it.
     */
    public void readState(KeycloakSession session) {
        try {
            update(StateStore.read(session.getProvider(JpaConnectionProvider.class).getEntityManager()).orElse(null));
        } catch (RuntimeException e) {
            LOG.warnf("Cannot read the Switchyard state, the node stays %s: %s", recording ? CaptureState.RECORDING : CaptureState.SLEEPING, e.toString());
        }
    }

    /**
     * The committed state this node acts on, with its recording epoch, or {@code null} while it sleeps without a committed generation;
     * a protected writer reads it once and stays bound to its epoch (R-SPI-101).
     */
    public CaptureRecord view() {
        return record;
    }

    /** Whether the node captures and sends its changes (R-CAP-3). */
    public boolean recording() {
        return recording;
    }

    /** Runs after each change of the node's capture state, such as the node report (R-CAP-12). */
    public void onChange(Runnable listener) {
        this.onChange = listener;
    }

    public long refreshIntervalMillis() {
        return refreshIntervalMillis;
    }

    /**
     * Holds the direct gate while a send reads the route and starts on it: a change away from the direct route waits until every send that
     * started on it holds a durable fence or finished, so none starts on the direct route once the node reports the proxy route
     * (R-PRX-111, T-430). Never change the state while holding it.
     */
    public GroupDispatch.Held initiating() {
        directGate.readLock().lock();
        return directGate.readLock()::unlock;
    }

    public CaptureRoute route() {
        CaptureRecord current = record;
        return current == null || current.state() != CaptureState.RECORDING ? CaptureRoute.PROXY : current.route();
    }

    /**
     * The record this node acts on, with its age by the node's clock, or SLEEPING without a record or an age unless a committed generation
     * remains (R-CAP-5, R-CAP-30).
     */
    public CaptureReport report() {
        CaptureRecord current = record;
        if (current == null) {
            return sleeping();
        }
        return new CaptureReport(cluster, current, true, Math.max(0, clock.getAsLong() - current.storedAt()), refreshIntervalMillis);
    }

    private CaptureReport sleeping() {
        return new CaptureReport(cluster, new CaptureRecord(CaptureState.SLEEPING, null, null, null, null, null, null), false, null, refreshIntervalMillis);
    }

    /** Adds the outbox counts read in the current request's transaction (R-SPI-93). */
    public CaptureReport report(KeycloakSession session, CaptureReport report) {
        OutboxSummary summary = outbox.durable() ? outbox.summary(session) : null;
        return new CaptureReport(report.cluster(), report.record(), report.stored(), report.ageMillis(), report.refreshIntervalMillis(), summary, report.protection());
    }

    /** Reads the record in the session's transaction; a failed read logs a {@code WARN} and keeps the previous state (R-CAP-2). */
    public void read(KeycloakSession session) {
        try {
            update(parse(session.getProvider(ServerConfigStorageProvider.class).find(KEY).orElse(null)));
        } catch (RuntimeException e) {
            LOG.warnf("Cannot read the capture record %s, the node stays %s: %s", KEY, recording ? CaptureState.RECORDING : CaptureState.SLEEPING,
                    e.toString());
        }
    }

    /**
     * Stores {@code RECORDING} as the capture record, or removes the record for {@code SLEEPING}, if that changes the database, and after
     * the commit acts on it and notifies the other nodes of the cluster (R-CAP-1); returns the report of the record that the node will act
     * on. {@code SLEEPING} also deletes the cluster's outbox entries in the same transaction, so a clone made while Switchyard sleeps
     * carries none (R-SPI-85).
     */
    public CaptureReport store(KeycloakSession session, CaptureState state) {
        return store(session, state, null);
    }

    /** Stores the route with the capture state, or keeps the stored route when {@code route} is {@code null}. */
    public CaptureReport store(KeycloakSession session, CaptureState state, CaptureRoute route) {
        if (state == CaptureState.SLEEPING) {
            int purged = outbox.purge(session);
            if (purged > 0) {
                LOG.infof("Switchyard on %s deleted %d outbox entries, as it sleeps now", cluster, purged);
            }
        }
        ServerConfigStorageProvider storage = session.getProvider(ServerConfigStorageProvider.class);
        String raw = storage.find(KEY).orElse(null);
        CaptureRecord stored;
        try {
            stored = parse(raw);
        } catch (RuntimeException e) {
            LOG.warnf("Replacing the capture record %s that cannot be read: %s", KEY, e.toString());
            stored = null;
        }
        CaptureRoute nextRoute = route == null ? stored == null ? CaptureRoute.PROXY : stored.route() : route;
        boolean unchanged = state == CaptureState.RECORDING
                ? stored != null && stored.state() == CaptureState.RECORDING && stored.route() == nextRoute
                : raw == null;
        if (unchanged) {
            update(stored);
            return report();
        }
        CaptureRecord next = state == CaptureState.RECORDING ? new CaptureRecord(state, clock.getAsLong(), nextRoute, null, null, null, null) : null;
        if (next == null) {
            storage.remove(KEY);
        } else {
            storage.store(KEY, format(next));
        }
        session.getTransactionManager().enlistAfterCompletion(new AbstractKeycloakTransaction() {
            @Override
            protected void commitImpl() {
                update(next);
                session.getProvider(ClusterProvider.class).notify(TASK_KEY, ClearCacheEvent.getInstance(), true);
            }

            @Override
            protected void rollbackImpl() {
            }
        });
        return next == null ? sleeping() : new CaptureReport(cluster, next, true, 0L, refreshIntervalMillis);
    }

    void update(CaptureRecord next) {
        boolean nowRecording = next != null && next.state() == CaptureState.RECORDING;
        CaptureRoute previousRoute = route();
        CaptureRoute nextRoute = next == null ? CaptureRoute.PROXY : next.route();
        boolean routeChanged = previousRoute != nextRoute;
        boolean stateChanged = recording != nowRecording;
        CaptureRecord previous = record;
        boolean leavingDirect = previousRoute == CaptureRoute.DIRECT && nextRoute != CaptureRoute.DIRECT;
        if (leavingDirect) {
            directGate.writeLock().lock();
        }
        try {
            record = nowRecording || next != null && next.generation() != null ? next : null;
        } finally {
            if (leavingDirect) {
                directGate.writeLock().unlock();
            }
        }
        if (stateChanged) {
            recording = nowRecording;
            LOG.infof("Switchyard on this node of %s is now %s", cluster, nowRecording ? CaptureState.RECORDING : CaptureState.SLEEPING);
        }
        if (stateChanged || routeChanged || !Objects.equals(previous, record)) {
            onChange.run();
        }
    }

    static String format(CaptureRecord value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    static CaptureRecord parse(String value) {
        if (value == null) {
            return null;
        }
        CaptureRecord parsed;
        try {
            parsed = MAPPER.readValue(value, CaptureRecord.class);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("not a capture record: " + value, e);
        }
        if (parsed == null || parsed.state() == null || parsed.storedAt() == null) {
            throw new IllegalArgumentException("not a capture record: " + value);
        }
        return parsed;
    }
}
