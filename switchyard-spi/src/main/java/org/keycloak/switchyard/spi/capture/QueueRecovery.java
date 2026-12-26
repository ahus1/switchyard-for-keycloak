// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.NodeReply;
import org.keycloak.switchyard.spi.store.DispatchStore;

/**
 * Recovers the groups that the controller accepted into a queue but can no longer settle, from what a node report answers (R-SPI-107, R-SPI-117).
 * A new queue makes every group accepted into another one due again, page by page, and a later reply repeats a sweep that failed; a reply that finds the target ready and the direction idle
 * makes due again the groups still queued in that queue that this node read before the report. Either way a group is rescheduled only if it is
 * still queued at the version read, so a group that an outcome settled meanwhile, or that another node rescheduled, stays as it is.
 */
public final class QueueRecovery implements GroupDispatch.QueueView {

    /** The groups read before a node report, with the queue and epoch they were read under; {@code seq} orders the reports. */
    public record Poll(long seq, String epoch, String incarnation, List<DispatchStore.Queued> rows) {
    }

    private final ClusterName source;
    private final Supplier<String> epoch;
    private final GroupDispatch.Transactions transactions;
    private final LongSupplier clock;
    private final int pageSize;
    private final Runnable reportNow;
    private final Runnable wake;
    private volatile String known;
    private volatile long seenAt;
    private volatile long requestTimeoutMillis;
    private long polls;
    private long answeredUpTo;
    private String idleCursor;
    private boolean sweepOwed;

    /**
     * @param epoch the current recording epoch, or {@code null} outside a recording cycle
     * @param reportNow asks for a node report soon
     * @param wake wakes the relay to send what became due
     */
    public QueueRecovery(ClusterName source, Supplier<String> epoch, GroupDispatch.Transactions transactions, LongSupplier clock, int pageSize,
            Runnable reportNow, Runnable wake) {
        this.source = source;
        this.epoch = epoch;
        this.transactions = transactions;
        this.clock = clock;
        this.pageSize = pageSize;
        this.reportNow = reportNow;
        this.wake = wake;
    }

    @Override
    public String current() {
        return known;
    }

    @Override
    public long lostFence(long now) {
        return Math.max(now, seenAt + requestTimeoutMillis);
    }

    @Override
    public void refresh(String named) {
        reportNow.run();
    }

    /** Reads the next page of the groups queued in the known queue before a node report is sent, so that whatever it reads precedes the reply. */
    public synchronized Poll beforeReport() {
        String currentEpoch = epoch.get();
        String incarnation = known;
        List<DispatchStore.Queued> rows = List.of();
        if (currentEpoch != null && incarnation != null) {
            String after = idleCursor;
            rows = transactions.call(em -> DispatchStore.queuedIn(em, source, currentEpoch, incarnation, after, pageSize));
            idleCursor = rows.size() < pageSize ? null : rows.get(rows.size() - 1).groupId();
        }
        return new Poll(++polls, currentEpoch, incarnation, rows);
    }

    /** Acts on the reply to the report of {@code poll}; a reply to an older report than one already answered changes nothing. */
    public synchronized void answered(Poll poll, NodeReply reply) {
        if (poll.seq() <= answeredUpTo || reply == null || reply.queueId() == null) {
            return;
        }
        answeredUpTo = poll.seq();
        String currentEpoch = epoch.get();
        requestTimeoutMillis = reply.requestTimeoutMillis();
        if (!reply.queueId().equals(known)) {
            // R-SPI-107: published before the sweep, so an acceptance that commits behind the sweep sees it and reschedules itself
            seenAt = clock.getAsLong();
            known = reply.queueId();
            idleCursor = null;
            sweepOwed = true;
        }
        if (sweepOwed) {
            // a sweep that fails, for example on a cancelled statement, is owed until a later reply completes it
            if (currentEpoch != null && sweep(currentEpoch, reply.queueId()) > 0) {
                wake.run();
            }
            sweepOwed = false;
            return;
        }
        // R-SPI-117: only a fresh reply for the queue and epoch the groups were read under proves they are stranded
        if (reply.targetReady() && reply.directionIdle() && reply.queueId().equals(poll.incarnation()) && poll.epoch() != null
                && poll.epoch().equals(currentEpoch) && !poll.rows().isEmpty()
                && transactions.call(em -> DispatchStore.reschedule(em, poll.rows(), clock.getAsLong())) > 0) {
            wake.run();
        }
    }

    private int sweep(String currentEpoch, String current) {
        int rescheduled = 0;
        String after = null;
        while (true) {
            String from = after;
            List<DispatchStore.Queued> page = transactions.call(em -> DispatchStore.obsoleteQueued(em, source, currentEpoch, current, from, pageSize));
            if (page.isEmpty()) {
                return rescheduled;
            }
            // D-387: the replaced queue may still deliver a group until its request timed out
            long fence = lostFence(clock.getAsLong());
            rescheduled += transactions.call(em -> DispatchStore.rescheduleLost(em, page, fence));
            if (page.size() < pageSize) {
                return rescheduled;
            }
            after = page.get(page.size() - 1).groupId();
        }
    }
}
