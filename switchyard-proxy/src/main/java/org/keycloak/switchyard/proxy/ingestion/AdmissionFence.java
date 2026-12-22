// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import java.time.Clock;
import java.util.Objects;
import java.util.function.Supplier;

import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore.Admission;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore.Rejection;

/**
 * Builds the admission check of a batch, which the store runs under its lock immediately before it sequences or changes anything (R-ING-7, R-ING-9, R-ING-10).
 * It refuses a batch while the controller has no established recording epoch or the batch carries another, once its accept-by deadline is missing, malformed
 * or past, and when its expected target queue incarnation is missing or not the current one.
 * The deadline is read at admission, not at arrival, so a request that arrived in time but waited past its deadline is refused; an admitted batch is delivered
 * later under the apply rules whatever its deadline.
 */
public final class AdmissionFence {

    private final Supplier<String> establishedEpoch;
    private final Clock clock;

    /**
     * @param establishedEpoch the controller's active recording epoch, or null while it has none established
     * @param clock            the clock against which the accept-by deadline is checked
     */
    public AdmissionFence(Supplier<String> establishedEpoch, Clock clock) {
        this.establishedEpoch = Objects.requireNonNull(establishedEpoch);
        this.clock = Objects.requireNonNull(clock);
    }

    /**
     * @param acceptBy        the value of {@code Switchyard-Accept-By}, epoch milliseconds, or null when the request has none
     * @param expectedQueueId the value of {@code Switchyard-Queue-Id}, or null when the request has none
     */
    public Admission admission(SwitchyardBatch batch, String acceptBy, String expectedQueueId) {
        String epoch = batch.recordingEpoch();
        Long deadline = parse(acceptBy);
        return queueId -> {
            String established = establishedEpoch.get();
            if (established == null || !established.equals(epoch)) {
                return Rejection.EPOCH;
            }
            if (deadline == null || clock.millis() > deadline) {
                return Rejection.DEADLINE;
            }
            if (!queueId.equals(expectedQueueId)) {
                return Rejection.QUEUE_ID;
            }
            return null;
        };
    }

    private static Long parse(String acceptBy) {
        if (acceptBy == null) {
            return null;
        }
        try {
            return Long.parseLong(acceptBy.strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
