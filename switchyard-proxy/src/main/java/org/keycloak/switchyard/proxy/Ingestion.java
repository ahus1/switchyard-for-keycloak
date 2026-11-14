// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import io.vertx.core.Future;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.IngestResponse;
import org.keycloak.switchyard.common.SwitchyardBatch;

/** Accepts validated batches from either cluster in every cutover mode (R-ING-1, R-ING-5). */
@ApplicationScoped
public class Ingestion {

    private final SwitchyardEventStore store;

    @Inject
    public Ingestion(SwitchyardEventStore store) {
        this.store = store;
    }

    /**
     * Stores the batch for the peer of its source cluster, which assigns its {@code seqId} (R-ING-2, A-8).
     * The future is the seam for synchronous delivery, which completes it once the outcome is known.
     */
    public Future<IngestResponse> ingest(SwitchyardBatch batch) {
        long seqId = store.store(batch);
        return Future.succeededFuture(new IngestResponse(seqId, DeliveryOutcome.QUEUED));
    }
}
