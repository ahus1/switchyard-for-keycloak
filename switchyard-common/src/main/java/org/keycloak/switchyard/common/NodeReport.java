// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * What a node sends to the proxy's management interface about itself (R-CAP-12, R-PRE-7, D-171).
 *
 * @param cluster                the cluster the node belongs to
 * @param nodeName               the node's name, unique in its cluster
 * @param captureState           the node's capture state (R-CAP-12)
 * @param route                  the route this node uses for captured changes (R-SPI-92)
 * @param peerConfigured         whether the node has a peer URL
 * @param peerReachable          whether this node reaches the other cluster's capture endpoint, or {@code null} until checked
 * @param peerCheckedAt          when this node last checked the other cluster, by its own clock
 * @param refreshIntervalMillis  how often the node sends its report and reads the capture record again; the proxy counts the node as not reporting after two of them (R-CAP-15)
 * @param cacheCluster           the name of the node's cache cluster; {@code null} without a transport
 * @param view                   the node's view of its cache cluster
 * @param sharedDatabase         the cache clusters that share the node's database, with their members
 * @param facts                  the facts the preflight compares (R-PRE-7)
 * @param sentAt                 the node's clock at sending, in epoch milliseconds
 * @param incarnation            the node process's identity, which orders its reports and matches its departure; {@code null} from a node that does not send it (R-CAP-15, R-CAP-20)
 * @param sequence               the sequence of the report within its process (R-CAP-15)
 * @param departing              whether the process is shutting down (R-CAP-19)
 * @param recording              the node's confirmation of recording; {@code null} from a node that does not report it (R-CAP-31)
 * @param obligations            the process's committed and confirmed obligations of the epoch it records; {@code null} while it sleeps (R-STA-45)
 * @param controllerAheadMillis  the controller's clock when it answered the node's previous report, less the node's clock when the answer arrived: the least
 *                               by which the controller's clock is ahead of the node's; {@code null} until an answer carried the controller's clock (R-PRE-17)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record NodeReport(ClusterName cluster, String nodeName, CaptureState captureState, CaptureRoute route, boolean peerConfigured, Boolean peerReachable, Long peerCheckedAt,
        long refreshIntervalMillis, String cacheCluster, View view, List<CacheCluster> sharedDatabase, Facts facts, long sentAt, UUID incarnation,
        long sequence, boolean departing, @JsonInclude(JsonInclude.Include.NON_NULL) Recording recording,
        @JsonInclude(JsonInclude.Include.NON_NULL) ObligationCounts obligations, @JsonInclude(JsonInclude.Include.NON_NULL) Long controllerAheadMillis) {

    /**
     * How far the clocks of a node and the controller may differ (R-PRE-17); a delay of a report or its answer only hides a difference,
     * so a difference beyond this one is certain.
     */
    public static final long CLOCK_TOLERANCE_MILLIS = 2_000;

    public NodeReport {
        route = route == null ? CaptureRoute.PROXY : route;
        sharedDatabase = sharedDatabase == null ? List.of() : List.copyOf(sharedDatabase);
    }

    /** A report without a confirmation of recording. */
    public NodeReport(ClusterName cluster, String nodeName, CaptureState captureState, CaptureRoute route, boolean peerConfigured, Boolean peerReachable,
            Long peerCheckedAt, long refreshIntervalMillis, String cacheCluster, View view, List<CacheCluster> sharedDatabase, Facts facts, long sentAt,
            UUID incarnation, long sequence, boolean departing) {
        this(cluster, nodeName, captureState, route, peerConfigured, peerReachable, peerCheckedAt, refreshIntervalMillis, cacheCluster, view, sharedDatabase,
                facts, sentAt, incarnation, sequence, departing, null, null, null);
    }

    /** A report from before direct routing uses the proxy route and has no peer check yet. */
    public NodeReport(ClusterName cluster, String nodeName, CaptureState captureState, long refreshIntervalMillis, String cacheCluster,
            View view, List<CacheCluster> sharedDatabase, Facts facts, long sentAt) {
        this(cluster, nodeName, captureState, CaptureRoute.PROXY, false, null, null, refreshIntervalMillis, cacheCluster, view, sharedDatabase, facts, sentAt, null, 0, false);
    }

    public NodeReport(ClusterName cluster, String nodeName, CaptureState captureState, CaptureRoute route, boolean peerConfigured,
            Boolean peerReachable, Long peerCheckedAt, long refreshIntervalMillis, String cacheCluster, View view,
            List<CacheCluster> sharedDatabase, Facts facts, long sentAt) {
        this(cluster, nodeName, captureState, route, peerConfigured, peerReachable, peerCheckedAt, refreshIntervalMillis, cacheCluster, view, sharedDatabase, facts,
                sentAt, null, 0, false);
    }

    public NodeReport withSentAt(long sentAt) {
        return new NodeReport(cluster, nodeName, captureState, route, peerConfigured, peerReachable, peerCheckedAt, refreshIntervalMillis, cacheCluster, view,
                sharedDatabase, facts, sentAt, incarnation, sequence, departing, recording, obligations, controllerAheadMillis);
    }

    public NodeReport withPeerProbe(boolean reachable, long checkedAt) {
        return new NodeReport(cluster, nodeName, captureState, route, peerConfigured, reachable, checkedAt, refreshIntervalMillis, cacheCluster, view,
                sharedDatabase, facts, sentAt, incarnation, sequence, departing, recording, obligations, controllerAheadMillis);
    }

    public NodeReport withProcess(UUID incarnation, long sequence) {
        return new NodeReport(cluster, nodeName, captureState, route, peerConfigured, peerReachable, peerCheckedAt, refreshIntervalMillis, cacheCluster, view,
                sharedDatabase, facts, sentAt, incarnation, sequence, departing, recording, obligations, controllerAheadMillis);
    }

    public NodeReport withRecording(Recording recording) {
        return new NodeReport(cluster, nodeName, captureState, route, peerConfigured, peerReachable, peerCheckedAt, refreshIntervalMillis, cacheCluster, view,
                sharedDatabase, facts, sentAt, incarnation, sequence, departing, recording, obligations, controllerAheadMillis);
    }

    public NodeReport withObligations(ObligationCounts obligations) {
        return new NodeReport(cluster, nodeName, captureState, route, peerConfigured, peerReachable, peerCheckedAt, refreshIntervalMillis, cacheCluster, view,
                sharedDatabase, facts, sentAt, incarnation, sequence, departing, recording, obligations, controllerAheadMillis);
    }

    public NodeReport withControllerAhead(Long controllerAheadMillis) {
        return new NodeReport(cluster, nodeName, captureState, route, peerConfigured, peerReachable, peerCheckedAt, refreshIntervalMillis, cacheCluster, view,
                sharedDatabase, facts, sentAt, incarnation, sequence, departing, recording, obligations, controllerAheadMillis);
    }

    /** The least by which the node's clock was ahead of the controller's, from the controller's receipt of this report by its clock (R-PRE-17). */
    public long nodeAheadMillis(long receivedAt) {
        return sentAt - receivedAt;
    }

    /** Whether the node's clock is certainly ahead of the controller's by more than the tolerance (R-PRE-17). */
    public boolean nodeAhead(long receivedAt) {
        return nodeAheadMillis(receivedAt) > CLOCK_TOLERANCE_MILLIS;
    }

    /** Whether the controller's clock is certainly ahead of the node's by more than the tolerance, by the node's last measurement (R-PRE-17). */
    public boolean controllerAhead() {
        return controllerAhead(controllerAheadMillis);
    }

    public static boolean controllerAhead(Long controllerAheadMillis) {
        return controllerAheadMillis != null && controllerAheadMillis > CLOCK_TOLERANCE_MILLIS;
    }

    public NodeReport asDeparture() {
        return new NodeReport(cluster, nodeName, captureState, route, peerConfigured, peerReachable, peerCheckedAt, refreshIntervalMillis, cacheCluster, view,
                sharedDatabase, facts, sentAt, incarnation, sequence, true, recording, obligations, controllerAheadMillis);
    }

    /**
     * The node's confirmation of recording (R-CAP-31).
     *
     * @param epoch                the epoch the node's capture view records, or {@code null} while it sleeps
     * @param bootstrapped         whether Keycloak's bootstrap has completed on the node
     * @param confirmedEpoch       {@code epoch} once the node is bootstrapped and no transaction that might not record is still open; else
     *                             {@code null}
     * @param waitingTransactions  how many of the node's transactions decided not to record, or have not decided yet, and are still open
     * @param oldestWaitingMillis  the age of the oldest of them by the node's clock; {@code null} when there are none
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Recording(String epoch, boolean bootstrapped, String confirmedEpoch, int waitingTransactions, Long oldestWaitingMillis) {
    }

    /**
     * A cache cluster's view.
     *
     * @param id      the view's ID; {@code null} without a transport
     * @param members the names of the members in the view
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record View(String id, List<String> members) {

        public View {
            members = members == null ? List.of() : List.copyOf(members);
        }
    }

    /**
     * A cache cluster that shares the node's database.
     *
     * @param name    the cache cluster's name
     * @param members the names of its members
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CacheCluster(String name, List<String> members) {

        public CacheCluster {
            members = members == null ? List.of() : List.copyOf(members);
        }
    }

    /**
     * The per-node facts of R-PRE-7, apart from the node's clock, which is {@code sentAt}.
     *
     * @param switchyardVersion     the version of the extension
     * @param keycloakVersion       the Keycloak version
     * @param keyId                 the ID of the encryption key, never the key
     * @param dispatchTimeoutMillis the dispatch timeout
     * @param providers             the loaded provider IDs of each SPI the extension wraps and of the realm and admin realm resource SPIs, by SPI ID
     * @param bypassedWrappers      the wrappers that an option bypasses (R-PRE-6)
     * @param directApplyWindowMillis the window within which a peer must apply a change on the direct route; 0 when the node does not report it (R-PRE-18)
     * @param persistentUserSessions whether Keycloak keeps online user sessions in its database, or {@code null} when the node does not report it (R-PRE-19)
     * @param sessionBatches         whether Keycloak writes user sessions in batches outside the change's transaction, or {@code null} when the node does not report it (R-PRE-20)
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Facts(String switchyardVersion, String keycloakVersion, String keyId, long dispatchTimeoutMillis,
            Map<String, List<String>> providers, List<String> bypassedWrappers, long directApplyWindowMillis,
            @JsonInclude(JsonInclude.Include.NON_NULL) Boolean persistentUserSessions, @JsonInclude(JsonInclude.Include.NON_NULL) Boolean sessionBatches) {

        public Facts {
            providers = providers == null ? Map.of() : Map.copyOf(providers);
            bypassedWrappers = bypassedWrappers == null ? List.of() : List.copyOf(bypassedWrappers);
        }

        /** Facts from a node that does not report its direct apply window. */
        public Facts(String switchyardVersion, String keycloakVersion, String keyId, long dispatchTimeoutMillis,
                Map<String, List<String>> providers, List<String> bypassedWrappers) {
            this(switchyardVersion, keycloakVersion, keyId, dispatchTimeoutMillis, providers, bypassedWrappers, 0, null, null);
        }
    }
}
