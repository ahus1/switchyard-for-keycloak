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
 * Nothing it counts is lost: the sources keep the obligations of the batches and of the parked keys until they learn an outcome, and send them again
 * to the next controller (R-DLV-30), and an echo repeats a sign-out or deletion that its target already holds (L-56).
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
        discardLines().forEach(LOG::info);
        recordingLine().ifPresent(LOG::info);
    }

    /** One line per target with batches or parked keys, without reading the files, which the store's writers delete as it closes (R-PRX-81). */
    List<String> discardLines() {
        List<String> lines = new ArrayList<>();
        for (ClusterName target : ClusterName.values()) {
            store.discardReport(target).ifPresent(report -> lines.add(
                    ("Shutdown discards the queue of %s: %d batches in memory, %d of them in delivery, and %d spilled batches, of %d bytes, seqId %s, the oldest queued at %s, "
                            + "and %d parked keys; the clusters keep these changes in their outboxes and send them again to the next controller%s")
                            .formatted(target, report.inMemory(), report.inDelivery(), report.spilled(), report.bytes(),
                                    report.fromSeqId() == null ? "none" : report.fromSeqId() + " to " + report.toSeqId(),
                                    report.oldestQueuedAt() == null ? "never" : report.oldestQueuedAt().truncatedTo(ChronoUnit.SECONDS), report.parkedKeys(),
                                    report.echoes() == 0 ? "" : ", apart from %d echoes of sign-outs and deletions that %s already holds".formatted(report.echoes(), target))));
        }
        return lines;
    }

    /** The notice for a shutdown while the clusters record: what needs the controller waits in their outboxes (R-DLV-9). */
    Optional<String> recordingLine() {
        if (states.current().capture() != CaptureState.RECORDING) {
            return Optional.empty();
        }
        return Optional.of("The controller shuts down while the clusters record; they keep the changes that need it in their outboxes and send them once a controller runs again");
    }
}
