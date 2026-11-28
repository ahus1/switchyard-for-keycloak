// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.freeze;

import java.time.Instant;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.state.StateStore;

/**
 * Counts, in memory, the writes that the {@link WriteGate} refused per code since Switchyard last woke, and the unknown writes per key since the proxy started
 * (R-LOG-4, D-196, D-200).
 */
@ApplicationScoped
public class WriteStats {

    static final int MAX_KEYS = 1_000;
    static final String OTHER = "other";

    private static final Logger LOG = Logger.getLogger(WriteStats.class);

    @Inject
    StateStore modes;

    private final Map<StatusCode, Long> refused = new EnumMap<>(StatusCode.class);
    private final Map<String, Long> unknown = new LinkedHashMap<>();
    private Instant woke;
    private boolean otherLogged;

    public synchronized void refused(StatusCode code) {
        syncWake();
        refused.merge(code, 1L, Long::sum);
    }

    /** Counts an unknown write and returns the key it counted under: its own, or {@code other} beyond the bound. */
    public synchronized String unknown(String key) {
        String counted = key;
        if (!unknown.containsKey(key) && unknown.size() >= MAX_KEYS + (unknown.containsKey(OTHER) ? 1 : 0)) {
            counted = OTHER;
            if (!otherLogged) {
                otherLogged = true;
                LOG.warnf("The proxy counts unknown writes of at most %d keys; the writes of further keys are counted under \"%s\"", MAX_KEYS, OTHER);
            }
        }
        unknown.merge(counted, 1L, Long::sum);
        return counted;
    }

    /** The refused writes per code since Switchyard last woke. */
    public synchronized Map<StatusCode, Long> refused() {
        syncWake();
        var copy = new EnumMap<StatusCode, Long>(StatusCode.class);
        copy.putAll(refused);
        return copy;
    }

    /** When the counts of {@link #refused()} start: the change of capture state to RECORDING they synced to, or {@code null} while Switchyard has not woken since the proxy started. */
    public synchronized Instant since() {
        syncWake();
        return woke;
    }

    /** The unknown writes per key since the proxy started; the writes of keys beyond the bound are under {@code other}. */
    public synchronized Map<String, Long> unknown() {
        return new LinkedHashMap<>(unknown);
    }

    /** The counts of refusals start again when the capture state last changed to RECORDING. */
    private void syncWake() {
        var state = modes.current();
        if (state.capture() == CaptureState.RECORDING && state.captureChangedAt() != null && !state.captureChangedAt().equals(woke)) {
            woke = state.captureChangedAt();
            refused.clear();
        }
    }
}
