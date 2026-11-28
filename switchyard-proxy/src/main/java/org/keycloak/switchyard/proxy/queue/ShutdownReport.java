// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import io.quarkus.runtime.ShutdownEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.state.StateStore;

/**
 * Logs what a shutdown discards: one line per target with the counts of its batches and parked keys, from the store's counters (R-DLV-9, R-DLV-10).
 * It names no batch, user or resync body, as a queue can hold more batches than a log can carry.
 */
@ApplicationScoped
public class ShutdownReport {

    private static final Logger LOG = Logger.getLogger(ShutdownReport.class);

    private final SwitchyardEventStore store;
    private final StateStore states;

    @Inject
    public ShutdownReport(SwitchyardEventStore store, StateStore states) {
        this.store = store;
        this.states = states;
    }

    void onShutdown(@Observes ShutdownEvent event) {
        discardLines().forEach(LOG::warn);
        recordingLine().ifPresent(LOG::warn);
    }

    /**
     * One line per target with batches or parked keys, without reading the files, which the store's writers delete as it closes (R-PRX-81).
     * Neither the files nor the key file survive the proxy, as the key that encrypts them is only in memory.
     */
    List<String> discardLines() {
        List<String> lines = new ArrayList<>();
        for (ClusterName target : ClusterName.values()) {
            store.discardReport(target).ifPresent(report -> lines.add(
                    ("Shutdown discards the queue of %s: %d batches in memory, %d of them in delivery, and %d spilled batches, of %d bytes, seqId %s, the oldest queued at %s, and %d parked keys; "
                            + "they are lost, so clone the database of %s again or resync the users who changed since then").formatted(
                    target, report.inMemory(), report.inDelivery(), report.spilled(), report.bytes(),
                    report.fromSeqId() == null ? "none" : report.fromSeqId() + " to " + report.toSeqId(),
                    report.oldestQueuedAt() == null ? "never" : report.oldestQueuedAt().truncatedTo(ChronoUnit.SECONDS),
                    report.parkedKeys(), target.peer())));
        }
        return lines;
    }

    /** The warning for a shutdown while the clusters record: what they capture until a proxy runs again does not reach the peer. */
    Optional<String> recordingLine() {
        if (states.current().capture() != CaptureState.RECORDING) {
            return Optional.empty();
        }
        return Optional.of("The proxy shuts down while the clusters record; changes they capture until a proxy runs again do not reach the peer cluster");
    }
}
