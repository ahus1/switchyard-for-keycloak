// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * How the nodes of one cache cluster of a cluster record (R-CAP-16, R-CAP-17): {@code name} is null for a node without a transport,
 * {@code members} and {@code recording} count the members of the reported views and those that report RECORDING,
 * and {@code reporting} is false while no node has reported lately or none ever did.
 */
public record CacheClusterSummary(@JsonInclude(JsonInclude.Include.ALWAYS) String name, int members, int recording, boolean split, boolean reporting,
        List<View> views, List<String> notReporting, List<String> otherState) {

    /** A view that nodes report, with the nodes that report it; {@code id} is null for nodes without a transport. */
    public record View(@JsonInclude(JsonInclude.Include.ALWAYS) String id, List<String> members, List<String> reportedBy) {
    }

    /** Whether a member does not record: it reports another state or does not report. */
    public boolean hasNodesNotRecording() {
        return !notReporting.isEmpty() || !otherState.isEmpty();
    }

    /** The names of the members that do not record, sorted. */
    public List<String> nodesNotRecording() {
        return java.util.stream.Stream.concat(notReporting.stream(), otherState.stream()).sorted().toList();
    }

    /** Whether a live report carries a view ID, so the cache cluster has views that tell its members. */
    public boolean hasViews() {
        return reporting && views.stream().anyMatch(v -> v.id() != null);
    }
}
