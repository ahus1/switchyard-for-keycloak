// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.runtime.ShutdownEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.BatchSummary;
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

    @Inject
    public ShutdownReport(SwitchyardEventStore store, ObjectMapper mapper) {
        this.store = store;
        this.mapper = mapper;
    }

    void onShutdown(@Observes ShutdownEvent event) {
        List<String> lines = lines();
        lines.forEach(LOG::warn);
        if (!lines.isEmpty()) {
            LOG.warnf("Shutdown discarded %d batches; resync them through the cluster that sent them", lines.size());
        }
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
