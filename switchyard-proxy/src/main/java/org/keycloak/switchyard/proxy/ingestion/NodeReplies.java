// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import java.util.Objects;

import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.NodeReply;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;

/**
 * The controller's answer to a node report: the current incarnation of the queue toward the reporter's peer, whether the peer accepts batches of the
 * reporter's epoch, and whether that incarnation has settled everything of the reporter's direction (R-ING-8, R-ING-11). A source retries the work it
 * holds as queued only on a fresh answer that says both, so the answer only ever says idle for the direction it was sampled for.
 */
public final class NodeReplies {

    private final SwitchyardEventStore store;
    private final EpochGate gate;
    private final long requestTimeoutMillis;

    /** @param requestTimeoutMillis how long one delivery may take, after which a replaced queue delivers nothing more (D-387) */
    public NodeReplies(SwitchyardEventStore store, EpochGate gate, long requestTimeoutMillis) {
        this.store = Objects.requireNonNull(store);
        this.gate = Objects.requireNonNull(gate);
        this.requestTimeoutMillis = requestTimeoutMillis;
    }

    /** @param repliedAt the controller's clock at answering, which the node compares with its own (R-PRE-17) */
    public NodeReply reply(NodeReport report, long repliedAt) {
        ClusterName source = report.cluster();
        String epoch = report.recording() == null ? null : report.recording().epoch();
        SwitchyardEventStore.Direction direction = store.direction(source);
        return new NodeReply(direction.queueId(), gate.ready(source.peer(), epoch), direction.idle(), requestTimeoutMillis, repliedAt);
    }
}
