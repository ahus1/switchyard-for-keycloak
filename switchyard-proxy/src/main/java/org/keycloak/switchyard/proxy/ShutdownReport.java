// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.runtime.ShutdownEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.BatchSummary;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;

/**
 * Logs the batches a shutdown discards, each with the resync request that heals it (R-DLV-9).
 * The lines have the form of the SPI's failed-dispatch line (R-SPI-25), so the same extraction applies.
 */
@ApplicationScoped
public class ShutdownReport {

    private static final Logger LOG = Logger.getLogger(ShutdownReport.class);

    private final SwitchyardEventStore store;
    private final ObjectMapper mapper;
    private final StateStore states;

    @Inject
    public ShutdownReport(SwitchyardEventStore store, ObjectMapper mapper, StateStore states) {
        this.store = store;
        this.mapper = mapper;
        this.states = states;
    }

    void onShutdown(@Observes ShutdownEvent event) {
        List<String> lines = lines();
        lines.forEach(LOG::warn);
        if (!lines.isEmpty()) {
            LOG.warnf("Shutdown discarded %d batches; resync them through the cluster that sent them", lines.size());
        }
        spillLines().forEach(LOG::warn);
        recordingLine().ifPresent(LOG::warn);
    }

    /**
     * One line per target with spilled batches or parked keys, without reading the files, which the store's writers delete as it closes (R-DLV-9, R-PRX-81).
     * Neither the files nor the key file survive the proxy, as the key that encrypts them is only in memory.
     */
    List<String> spillLines() {
        List<String> lines = new ArrayList<>();
        for (ClusterName target : ClusterName.values()) {
            store.spillReport(target).ifPresent(report -> lines.add(
                    ("Shutdown discards the spill of %s: %d spilled batches of %d bytes, seqId %s, the oldest queued at %s, and %d parked keys; "
                            + "they are lost with the spill, so clone the database of the other cluster again or resync the users who changed since then (L-4)").formatted(
                    target, report.batches(), report.bytes(),
                    report.fromSeqId() == null ? "none" : report.fromSeqId() + " to " + report.toSeqId(),
                    report.oldestQueuedAt() == null ? "never" : report.oldestQueuedAt().truncatedTo(java.time.temporal.ChronoUnit.SECONDS),
                    report.parkedKeys())));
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

    List<String> lines() {
        List<String> lines = new ArrayList<>();
        for (ClusterName target : ClusterName.values()) {
            Set<Long> inFlight = store.inFlightSeqIds(target);
            for (QueuedBatch queued : store.open(target)) {
                var batch = queued.batch();
                BatchSummary summary = BatchSummary.of(batch.batchId(), batch.realm(), batch.items());
                lines.add("Shutdown discarded %s batch %d from %s for %s: %s; to resync, send %s".formatted(
                        inFlight.contains(queued.seqId()) ? "in-flight" : "queued", queued.seqId(),
                        batch.sourceCluster(), target, summary, json(summary)));
            }
        }
        return lines;
    }

    private String json(BatchSummary summary) {
        try {
            return mapper.writeValueAsString(summary.resync());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
