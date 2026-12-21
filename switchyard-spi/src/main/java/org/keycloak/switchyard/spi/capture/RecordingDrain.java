// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

import org.keycloak.models.utils.PostMigrationEvent;
import org.keycloak.provider.ProviderEventListener;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.NodeReport;

/**
 * Tracks the node's transactions that might commit a change without recording it, so the node confirms an epoch only once none is left and
 * Keycloak's bootstrap has completed (R-CAP-31).
 * A transaction enters before it reads the capture view, so none slips past a switch to recording; it leaves as soon as it decides to record,
 * or else at its completion, whether it commits, rolls back or fails.
 * Staged until T-416 enters the protected writer's transactions and T-432 reports the confirmation.
 */
public final class RecordingDrain {

    private final LongSupplier clock;
    private final Map<Ticket, Long> open = new ConcurrentHashMap<>();
    private volatile boolean bootstrapped;

    public RecordingDrain(LongSupplier clock) {
        this.clock = clock;
    }

    /** Enters a transaction before it reads the capture view. */
    public Ticket enter() {
        Ticket ticket = new Ticket();
        open.put(ticket, clock.getAsLong());
        return ticket;
    }

    /** Marks the end of Keycloak's bootstrap, whose migration, import and initial administrator run outside the drain. */
    public void bootstrapCompleted() {
        bootstrapped = true;
    }

    /** Ends the wait for bootstrap when Keycloak publishes {@link PostMigrationEvent} after it. */
    public ProviderEventListener bootstrapListener() {
        return event -> {
            if (event instanceof PostMigrationEvent) {
                bootstrapCompleted();
            }
        };
    }

    /**
     * The confirmation for the view the node acts on. Reads the view before the open transactions: a transaction that enters later reads
     * this view or a newer one.
     */
    public NodeReport.Recording confirmation(CaptureRecord view) {
        String epoch = view != null && view.state() == CaptureState.RECORDING ? view.recordingEpoch() : null;
        long now = clock.getAsLong();
        int waiting = 0;
        Long oldest = null;
        for (Long enteredAt : open.values()) {
            waiting++;
            oldest = oldest == null ? enteredAt : Math.min(oldest, enteredAt);
        }
        boolean ready = bootstrapped && waiting == 0;
        return new NodeReport.Recording(epoch, bootstrapped, ready ? epoch : null, waiting, oldest == null ? null : Math.max(0, now - oldest));
    }

    /** One transaction's place in the drain. */
    public final class Ticket implements AutoCloseable {

        private final AtomicBoolean left = new AtomicBoolean();

        private Ticket() {
        }

        /** Records what the transaction decided after reading the view; a recording transaction leaves at once. */
        public void decided(boolean recording) {
            if (recording) {
                close();
            }
        }

        /** Leaves at the transaction's completion; repeated calls do nothing. */
        @Override
        public void close() {
            if (left.compareAndSet(false, true)) {
                open.remove(this);
            }
        }
    }
}
