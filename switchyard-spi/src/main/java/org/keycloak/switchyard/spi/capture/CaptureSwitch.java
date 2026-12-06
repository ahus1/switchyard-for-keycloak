// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.util.function.LongSupplier;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jboss.logging.Logger;
import org.keycloak.cluster.ClusterProvider;
import org.keycloak.models.AbstractKeycloakTransaction;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.cache.infinispan.ClearCacheEvent;
import org.keycloak.storage.configuration.ServerConfigStorageProvider;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureReport;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.spi.SwitchyardConfig;
import org.keycloak.switchyard.spi.outbox.Outbox;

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
    // null while the node sleeps: the database has no record, or a SLEEPING record of an earlier release (R-CAP-1, R-CAP-4)
    private volatile CaptureRecord record;
    private volatile boolean recording;
    // R-STA-28: null until the relay read the counts first, and on Keycloak 26.6
    private volatile OutboxSummary outboxSummary;
    private volatile Runnable onChange = () -> {
    };

    CaptureSwitch(SwitchyardConfig config, LongSupplier clock, Outbox outbox) {
        this.cluster = config.cluster();
        this.refreshIntervalMillis = config.captureRefreshInterval().toMillis();
        this.clock = clock;
        this.outbox = outbox;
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
     * The record this node acts on, with its age by the node's clock, or SLEEPING without a record or an age (R-CAP-5), and the counts of
     * the cluster's outbox as the relay read them last (R-STA-28).
     */
    public CaptureReport report() {
        CaptureRecord current = record;
        if (current == null) {
            return sleeping();
        }
        return new CaptureReport(cluster, current, true, Math.max(0, clock.getAsLong() - current.storedAt()), refreshIntervalMillis, outboxSummary);
    }

    private CaptureReport sleeping() {
        return new CaptureReport(cluster, new CaptureRecord(CaptureState.SLEEPING, null), false, null, refreshIntervalMillis, outboxSummary);
    }

    /** The counts of the cluster's outbox, which the relay reads at most every ten seconds (R-STA-28, R-MET-27). */
    public void outboxSummary(OutboxSummary summary) {
        this.outboxSummary = summary;
    }

    /** The counts as the relay read them last, {@code null} before. */
    public OutboxSummary outboxSummary() {
        return outboxSummary;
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
        if (state == CaptureState.RECORDING && stored != null && stored.state() == CaptureState.RECORDING || state == CaptureState.SLEEPING && raw == null) {
            update(stored);
            return report();
        }
        CaptureRecord next = state == CaptureState.RECORDING ? new CaptureRecord(state, clock.getAsLong()) : null;
        if (next == null) {
            storage.remove(KEY);
        } else {
            storage.store(KEY, format(next));
        }
        session.getTransactionManager().enlistAfterCompletion(new AbstractKeycloakTransaction() {
            @Override
            protected void commitImpl() {
                if (next == null && outboxSummary != null) {
                    // R-SPI-85: the purge emptied the outbox, which the next read confirms
                    outboxSummary = OutboxSummary.EMPTY;
                }
                update(next);
                session.getProvider(ClusterProvider.class).notify(TASK_KEY, ClearCacheEvent.getInstance(), true);
            }

            @Override
            protected void rollbackImpl() {
            }
        });
        return next == null ? sleeping() : new CaptureReport(cluster, next, true, 0L, refreshIntervalMillis, outboxSummary);
    }

    void update(CaptureRecord next) {
        boolean nowRecording = next != null && next.state() == CaptureState.RECORDING;
        record = nowRecording ? next : null;
        if (recording != nowRecording) {
            recording = nowRecording;
            LOG.infof("Switchyard on this node of %s is now %s", cluster, nowRecording ? CaptureState.RECORDING : CaptureState.SLEEPING);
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
