// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import org.keycloak.switchyard.proxy.ingestion.NodeReports;

/** Tells pending outbox entries that stall from those under way (R-STA-8, D-382). */
final class OutboxStall {

    private OutboxStall() {
    }

    /**
     * Why the pending entries of a cluster's fresh counts stall, or {@code null} when they are under way: pending entries are the normal state under traffic, and a
     * peer that is not ready is a condition of its own.
     */
    static String reason(OutboxStatus outbox, boolean peerReady, long refreshIntervalMillis, NodeReports.Progress progress, long now) {
        if (outbox.state() != OutboxStatus.State.REPORTED || !outbox.pending() || !peerReady) {
            return null;
        }
        Long oldest = outbox.counts().oldestPendingCreatedAt();
        long age = oldest == null ? 0 : now - oldest;
        if (age > NodeReports.window(refreshIntervalMillis)) {
            return "the oldest for " + age / 1000 + " s";
        }
        if (progress.noConfirmations(outbox.counts().pending())) {
            return "no confirmations in the last " + progress.intervalMillis() / 1000 + " s";
        }
        return null;
    }
}
