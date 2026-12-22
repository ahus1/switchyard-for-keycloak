// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import jakarta.enterprise.context.ApplicationScoped;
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

    public void onShutdown() {
        for (Discard discard : discards()) {
            if (discard.recoverable()) {
                LOG.warn(discard.text());
            } else {
                LOG.error(discard.text());
            }
        }
        recordingLine().ifPresent(LOG::warn);
    }

    /** A line of what a shutdown discards, recoverable when its source sends all of it again to the next controller (R-DLV-9). */
    record Discard(boolean recoverable, String text) {
    }

    List<String> discardLines() {
        return discards().stream().map(Discard::text).toList();
    }

    /**
     * One line per target with batches or parked keys, without reading the files, which the store's writers delete as it closes (R-PRX-81).
     * Neither the files nor the key file survive the proxy, as the key that encrypts them is only in memory.
     * The batches that carry an attempt are not lost, as their source keeps their obligations until it learns an outcome; the others and the parked keys are.
     */
    List<Discard> discards() {
        List<Discard> lines = new ArrayList<>();
        for (ClusterName target : ClusterName.values()) {
            store.discardReport(target).ifPresent(report -> {
                long unknown = report.inMemory() + report.spilled() - report.protectedBatches();
                boolean recoverable = unknown == 0 && report.parkedKeys() == 0;
                String lost = "clone the database of %s again or resync the users who changed since then".formatted(target.peer());
                String fate = report.protectedBatches() == 0 ? "they are lost, so " + lost
                        : recoverable ? "all of them carry an attempt, so their sources send them again to the next controller"
                        : "%d of them carry an attempt, so their sources send them again to the next controller, but the other %d batches and the parked keys are lost, so %s"
                                .formatted(report.protectedBatches(), unknown, lost);
                lines.add(new Discard(recoverable,
                        ("Shutdown discards the queue of %s: %d batches in memory, %d of them in delivery, and %d spilled batches, of %d bytes, seqId %s, the oldest queued at %s, and %d parked keys; %s")
                                .formatted(target, report.inMemory(), report.inDelivery(), report.spilled(), report.bytes(),
                                        report.fromSeqId() == null ? "none" : report.fromSeqId() + " to " + report.toSeqId(),
                                        report.oldestQueuedAt() == null ? "never" : report.oldestQueuedAt().truncatedTo(ChronoUnit.SECONDS),
                                        report.parkedKeys(), fate)));
            });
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
