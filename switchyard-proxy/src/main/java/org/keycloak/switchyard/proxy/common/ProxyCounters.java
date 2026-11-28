// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;

/** The counters that the capabilities increase; {@link org.keycloak.switchyard.proxy.ProxyMetrics} registers them at start and implements this (D-293). */
public interface ProxyCounters {

    /** Counts a batch the queue accepted or refused because it was full. */
    void received(ClusterName target, boolean accepted);

    /** Counts a batch from a cluster behind its spill whose items the queue parked or dropped all, so that it took no {@code seqId} (R-PRX-84, R-MET-10). */
    void receivedParked(ClusterName target);

    /** Counts a delivery attempt: {@code APPLIED} as delivered, {@code QUEUED} as retried and {@code FAILED} as failed. */
    void attempt(ClusterName target, DeliveryOutcome outcome);

    /** Records the replication lag of a batch applied at the target, when it found no batch waiting at its acceptance (R-MET-11, D-217). */
    void replicated(ClusterName target, QueuedBatch queued);

    /** Counts a held request that ended with the batch applied ({@code released}) or with the hold timeout. */
    void held(ClusterName target, boolean timedOut);

    /** Counts a refused write by the name of the rule that refused it, or the bounded key of an unknown write (R-MET-15, R-MET-16). */
    void writeRefused(String rule);

    /** Counts an unknown write forwarded while Switchyard sleeps, by its bounded key (R-MET-16). */
    void writeUnknown(String key);

    /** Adds the time a delivery held its slot. */
    void slotUsed(ClusterName target, long nanos);
}
