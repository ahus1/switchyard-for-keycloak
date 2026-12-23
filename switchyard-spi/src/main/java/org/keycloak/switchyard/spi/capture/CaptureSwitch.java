// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.util.Objects;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.LongSupplier;

import org.jboss.logging.Logger;
import org.keycloak.cluster.ClusterProvider;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.cache.infinispan.ClearCacheEvent;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureReport;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.spi.SwitchyardConfig;
import org.keycloak.switchyard.spi.store.DispatchStore;
import org.keycloak.switchyard.spi.store.StateStore;

/**
 * The node's capture state, which its cluster shares as the decision stored in {@code SWITCHYARD_STATE} (R-CAP-1 … R-CAP-5, R-CAP-27, D-74, D-75).
 */
public final class CaptureSwitch {

    /** The limit up to which a node counts its obligations until a capture poll names the controller's (the default backlog limit, R-PRX-162). */
    public static final long DEFAULT_LIMIT = 100_000;

    /** The task key of the cluster notification that makes the other nodes read the record again (D-74). */
    public static final String TASK_KEY = "switchyard-capture";

    private static final Logger LOG = Logger.getLogger(CaptureSwitch.class);

    private final ClusterName cluster;
    private final long refreshIntervalMillis;
    private final LongSupplier clock;
    private final RecordingDrain drain;
    private final ReentrantReadWriteLock directGate = new ReentrantReadWriteLock();
    // null while the node sleeps without a committed generation (R-CAP-1, R-CAP-4); a sleeping state keeps its generation and destination
    // (R-CAP-30)
    private volatile CaptureRecord record;
    // the limit of the last capture poll, which the metrics count up to as well (R-STA-43, D-378)
    private volatile long limit = DEFAULT_LIMIT;
    private volatile boolean recording;
    private volatile Runnable onChange = () -> {
    };

    CaptureSwitch(SwitchyardConfig config, LongSupplier clock) {
        this.cluster = config.cluster();
        this.refreshIntervalMillis = config.captureRefreshInterval().toMillis();
        this.clock = clock;
        this.drain = new RecordingDrain(clock);
    }

    /** The node's transactions that might not record, which hold back its confirmation of recording (R-CAP-31). */
    public RecordingDrain drain() {
        return drain;
    }

    /**
     * Reads the state in {@code SWITCHYARD_STATE} in the session's transaction, as inherited by a clone, without adding a marker or epoch
     * the database does not hold (R-CAP-27); a failed read logs a {@code WARN} and keeps the previous state (R-CAP-2).
     */
    public void read(KeycloakSession session) {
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

    /**
     * Adds the counts of the recorded obligations read in the current request's transaction, up to one more than the controller's backlog
     * limit, which the node keeps for its metrics (R-SPI-93, R-STA-43); without a limit, up to the last one.
     */
    public CaptureReport report(KeycloakSession session, CaptureReport report, Long limit) {
        if (limit != null && limit >= 0) {
            this.limit = limit;
        }
        OutboxSummary summary = summary(session);
        return new CaptureReport(report.cluster(), report.record(), report.stored(), report.ageMillis(), report.refreshIntervalMillis(), summary, report.protection());
    }

    /** The exact counts of the cluster's obligations of the current recording epoch, {@code null} without one, for the preflight check (R-PRE-21). */
    public OutboxSummary exactSummary(KeycloakSession session) {
        CaptureRecord current = record;
        if (current == null || current.recordingEpoch() == null) {
            return null;
        }
        return DispatchStore.summary(session.getProvider(JpaConnectionProvider.class).getEntityManager(), cluster, current.recordingEpoch());
    }

    /** The counts of the cluster's obligations of the current recording epoch up to the last limit, none without one (R-SPI-93, R-MET-27). */
    public OutboxSummary summary(KeycloakSession session) {
        CaptureRecord current = record;
        if (current == null || current.recordingEpoch() == null) {
            return OutboxSummary.EMPTY;
        }
        return DispatchStore.summary(session.getProvider(JpaConnectionProvider.class).getEntityManager(), cluster, current.recordingEpoch(), limit);
    }

    /**
     * Acts on a decision this node committed or copied in a transaction that has ended, and notifies the other nodes of the cluster, which read
     * it from the database (R-CAP-1, D-74).
     */
    public void decided(KeycloakSession session, CaptureRecord state) {
        update(state);
        session.getProvider(ClusterProvider.class).notify(TASK_KEY, ClearCacheEvent.getInstance(), true);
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
}
