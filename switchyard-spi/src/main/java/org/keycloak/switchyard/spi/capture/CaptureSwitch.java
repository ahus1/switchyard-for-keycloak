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
import org.keycloak.switchyard.spi.SwitchyardConfig;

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
    private final CaptureState defaultState;
    private final long refreshIntervalMillis;
    private final LongSupplier clock;
    // null while the database has no record (R-CAP-4)
    private volatile CaptureRecord record;
    private volatile boolean recording;

    CaptureSwitch(SwitchyardConfig config, LongSupplier clock) {
        this.cluster = config.cluster();
        this.defaultState = config.defaultCaptureState();
        this.refreshIntervalMillis = config.captureRefreshInterval().toMillis();
        this.clock = clock;
        this.recording = defaultState == CaptureState.RECORDING;
    }

    /** Whether the node captures and sends its changes (R-CAP-3). */
    public boolean recording() {
        return recording;
    }

    public long refreshIntervalMillis() {
        return refreshIntervalMillis;
    }

    /** The record this node acts on, with its age by the node's clock, or the default without a record (R-CAP-5). */
    public CaptureReport report() {
        CaptureRecord current = record;
        if (current == null) {
            return new CaptureReport(cluster, new CaptureRecord(defaultState, null), false, null, refreshIntervalMillis);
        }
        return new CaptureReport(cluster, current, true, Math.max(0, clock.getAsLong() - current.storedAt()), refreshIntervalMillis);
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
     * Stores the state as the capture record if it differs from the stored one, and after the commit acts on it and notifies the other
     * nodes of the cluster (R-CAP-1); returns the report of the record that the node will act on.
     */
    public CaptureReport store(KeycloakSession session, CaptureState state) {
        ServerConfigStorageProvider storage = session.getProvider(ServerConfigStorageProvider.class);
        CaptureRecord stored;
        try {
            stored = parse(storage.find(KEY).orElse(null));
        } catch (RuntimeException e) {
            LOG.warnf("Replacing the capture record %s that cannot be read: %s", KEY, e.toString());
            stored = null;
        }
        if (stored != null && stored.state() == state) {
            update(stored);
            return report();
        }
        CaptureRecord next = new CaptureRecord(state, clock.getAsLong());
        storage.store(KEY, format(next));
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
        return new CaptureReport(cluster, next, true, 0L, refreshIntervalMillis);
    }

    private void update(CaptureRecord next) {
        CaptureState state = next == null ? defaultState : next.state();
        boolean nowRecording = state == CaptureState.RECORDING;
        record = next;
        if (recording != nowRecording) {
            recording = nowRecording;
            LOG.infof("Switchyard on this node of %s is now %s%s", cluster, state, next == null ? ", the default without a capture record" : "");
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
