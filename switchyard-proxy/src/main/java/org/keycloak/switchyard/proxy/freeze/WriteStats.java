// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.freeze;

import java.time.Instant;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.state.ProxySnapshot;

/**
 * Counts, in memory, the writes that the {@link WriteGate} refused per code since Switchyard last woke, and the unknown writes per key since the proxy started
 * (R-LOG-4, D-196, D-200).
 */
@ApplicationScoped
public class WriteStats {

    static final int MAX_KEYS = 1_000;
    static final String OTHER = "other";

    private static final Logger LOG = Logger.getLogger(WriteStats.class);

    private final Map<StatusCode, Long> refused = new EnumMap<>(StatusCode.class);
    private final Map<String, Long> unknown = new LinkedHashMap<>();
    private Instant woke;
    private boolean otherLogged;

    public synchronized void refused(StatusCode code) {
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
        var copy = new EnumMap<StatusCode, Long>(StatusCode.class);
        copy.putAll(refused);
        return copy;
    }

    /** When the counts of {@link #refused()} start: the proxy's change of capture state to RECORDING they start at, or {@code null} while Switchyard has not woken since the proxy started. */
    public synchronized Instant since() {
        return woke;
    }

    /** The unknown writes per key since the proxy started; the writes of keys beyond the bound are under {@code other}. */
    public synchronized Map<String, Long> unknown() {
        return new LinkedHashMap<>(unknown);
    }

    /** Starts the counts of refusals again when the applied state changes the capture state to RECORDING. */
    public synchronized void applied(ProxySnapshot previous, ProxySnapshot next) {
        boolean wasRecording = previous != null && previous.captureState() == CaptureState.RECORDING;
        if (next.captureState() == CaptureState.RECORDING && !wasRecording) {
            woke = Instant.now();
            refused.clear();
        }
    }
}
