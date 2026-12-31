// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.proxy.common.CacheClusterSummary;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.freeze.WriteRules;
import org.keycloak.switchyard.proxy.ingestion.CloneBarrier;
import org.keycloak.switchyard.proxy.ingestion.NodeReports;
import org.keycloak.switchyard.proxy.routing.Cutover;
import org.keycloak.switchyard.proxy.routing.ForcedCutover;
import org.keycloak.switchyard.proxy.state.ControllerStatus;
import org.keycloak.switchyard.proxy.state.Timeline;

/**
 * Body of {@code GET /q/switchyard/status} (R-STA-1); it never carries item contents.
 * {@code route} is the route of replication that the operator chose, {@code proxy} or {@code direct} (R-PRX-110, R-STA-28).
 * {@code capture} is the desired capture state, absent while it is unknown (R-PRX-29); {@code proxyVersion} is the proxy's release (R-STA-7).
 * {@code captureSince} is when the capture state last changed, absent while it is unknown (R-CAP-18), and {@code timeline} the latest changes (R-STA-16).
 * {@code cutover} describes the drain or the closing step in progress and is absent otherwise (R-PRX-42, R-PRX-45).
 * {@code forcedCutover} is the latest forced cutover with the source outbox entries of its pending batches, kept until the next cutover that is not forced or a restart
 * (R-PRX-46, R-LOG-14).
 * {@code advice} lists the next steps with what blocks each and its command (R-STA-11, D-174).
 * {@code nextSwitch} names the cluster that serves users, the next cutover or rollback and whether it can be requested now, or the switch in progress (R-STA-44).
 * {@code preflight} is the result of the last preflight check with its time, absent until one ran (R-PRE-1).
 * {@code writes} counts the writes that the proxies did not know, and shows the operator's rules (R-STA-18).
 * {@code controller} shows the known proxies, the pending capture operation, the freeze and the return barrier; it is absent while no proxy was ever known and nothing is pending (R-STA-35, R-STA-38).
 * {@code cloneReady} tells whether the database of the recording epoch's active source may be cloned for the standby, and {@code cloneReadiness} how far it is from that,
 * with the members that confirm the epoch, the reasons it waits and the database wait; both are absent while Switchyard does not record (R-STA-42, R-CAP-26).
 * {@code schemaVersion} is the version of this body (R-STA-15): added fields and codes keep it, a removed field or a changed meaning raises it.
 */
public record StatusResponse(int schemaVersion, String proxyVersion, Mode mode, CaptureRoute route, @JsonInclude(JsonInclude.Include.NON_NULL) CaptureState capture,
        @JsonInclude(JsonInclude.Include.NON_NULL) Instant captureSince, @JsonInclude(JsonInclude.Include.NON_NULL) Cutover cutover,
        @JsonInclude(JsonInclude.Include.NON_NULL) ForcedCutover forcedCutover, Timeline timeline, Map<ClusterName, Target> targets,
        List<Advice.Step> advice, Advice.NextSwitch nextSwitch, @JsonInclude(JsonInclude.Include.NON_NULL) Preflight.Result preflight, Writes writes,
        @JsonInclude(JsonInclude.Include.NON_NULL) ControllerStatus.View controller, @JsonInclude(JsonInclude.Include.NON_NULL) Boolean cloneReady,
        @JsonInclude(JsonInclude.Include.NON_NULL) CloneBarrier.Readiness cloneReadiness) {

    public static final int SCHEMA_VERSION = 2;

    /**
     * {@code unknown} counts the unknown writes per key, summed over the proxies that reported, each count since its proxy started (R-STA-18), the keys beyond a proxy's bound under {@code other};
     * it is absent while no proxy reported, so that no report is not shown as no unknown write.
     * The refused writes are in each proxy's {@code counters} under {@code controller.proxies}, as they count from the wake of that proxy and wake periods do not add up.
     * {@code rules} is absent when the option of the rules file is not set.
     * Schema version 2 removed {@code refused} and {@code since}, which the controller cannot count itself, and made the hold counts of a target absent-as-null while no proxy reported.
     */
    public record Writes(@JsonInclude(JsonInclude.Include.NON_NULL) Map<String, Long> unknown, @JsonInclude(JsonInclude.Include.NON_NULL) Rules rules) {
    }

    /** The operator's rules file in use: its path, SHA-256 hash, when it was loaded, at start or by the last valid reload, and its rules (R-STA-18). */
    public record Rules(String path, String sha256, Instant loadedAt, List<RuleView> rules) {
    }

    /** One rule of the file; {@code response} is absent when the rule sets none of its fields. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RuleView(String name, List<String> methods, List<String> pattern, WriteRules.Category category, ResponseView response) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ResponseView(Integer status, String message, String mediaType, String body) {
    }

    /**
     * What a cluster reports on its capture endpoint (R-STA-1); {@code reachable} tells whether the last attempt succeeded,
     * and the report fields are present only while it does.
     * {@code outbox} is absent while the cluster reports none: on Keycloak 26.6, which has no outbox, and until a node has counted (R-STA-28);
     * while the cluster does not answer, it holds the counts it reported last, and {@code outboxState} says so (R-STA-31, R-STA-33).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Capture(boolean reachable, CaptureState state, Boolean stored, Long ageMillis, Long refreshIntervalMillis, Outbox outbox,
            @JsonInclude(JsonInclude.Include.ALWAYS) OutboxStatus.State outboxState, Progress progress) {
    }

    /**
     * Whether the cluster's outstanding work towards the other cluster shrinks, stays, grows or is unknown (R-STA-45), by the obligations that its nodes newly
     * committed and saw confirmed per second over the same recent interval of {@code intervalMillis}; these are absent while the trend is unknown, and
     * {@code unknown} says why. {@code noConfirmations} is {@code true} when the outbox has outstanding work and no node saw an obligation confirmed during the interval.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Progress(NodeReports.Trend trend, Double committedPerSecond, Double confirmedPerSecond, Long intervalMillis, Boolean noConfirmations,
            List<NodeReports.Unobserved> unknown) {
    }

    /**
     * The counts of a cluster's outbox, up to 10 seconds old (R-STA-28); {@code oldestAgeMillis} is the age of the oldest entry by the proxy's clock, absent while there is none;
     * {@code maxBacklog} is the limit of {@code pending} and {@code deadLetters} together above which the cluster refuses a switch (R-STA-47);
     * {@code capped} is {@code true} when the cluster stopped counting above it, so that the counts are lower bounds (R-STA-43), absent otherwise.
     * {@code parkedGroups}, {@code oldestParkedAgeMillis}, {@code receipts} and {@code listedAttempts} are what the cluster holds to end its changes
     * without crossing the other cluster's, counted up to the same limit (R-STA-49); the age is absent without a parked group.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Outbox(long pending, long deadLetters, Long oldestAgeMillis, long maxBacklog, Boolean capped, long parkedGroups, Long oldestParkedAgeMillis,
            long receipts, long listedAttempts) {
    }

    /**
     * The state of one cluster and the queue towards it; {@code oldestPendingSeqId}, {@code oldestPendingAcceptedAt} and {@code lastError} are null when there are none,
     * and {@code keycloakVersion} and {@code switchyardVersion} until the cluster has reported them; {@code switchyardVersion} is the version
     * of the cluster's extension (R-STA-9).
     * {@code cacheClusters} tells per cache cluster how many nodes record and names those that do not (R-CAP-16, R-CAP-17).
     * {@code verdict} is OK, ATTENTION or PROBLEM, and {@code codes} the state codes behind it, empty when it is OK (R-STA-15).
     * {@code admission} tells whether the queue accepts batches, with {@code refusingSince} while it refuses and {@code lastRefusal}, the time of its last refusal,
     * absent if it refused none since it was created or purged (R-STA-51); {@code rates} are the batches per second that it accepted and delivered (R-STA-52).
     */
    public record Target(
            @JsonInclude(JsonInclude.Include.ALWAYS) String keycloakVersion,
            @JsonInclude(JsonInclude.Include.ALWAYS) String switchyardVersion,
            boolean ready,
            String verdict,
            List<StatusCode> codes,
            long pending,
            long delivered,
            long failed,
            long rejected,
            @JsonInclude(JsonInclude.Include.ALWAYS) Long held,
            @JsonInclude(JsonInclude.Include.ALWAYS) Long holdTimeouts,
            @JsonInclude(JsonInclude.Include.ALWAYS) Long holdOverflows,
            @JsonInclude(JsonInclude.Include.ALWAYS) Long oldestPendingSeqId,
            @JsonInclude(JsonInclude.Include.ALWAYS) Instant oldestPendingAcceptedAt,
            long inFlight,
            @JsonInclude(JsonInclude.Include.ALWAYS) String lastError,
            Capture capture,
            List<Node> nodes,
            List<CacheClusterSummary> cacheClusters,
            Spill spill,
            Admission admission,
            @JsonInclude(JsonInclude.Include.NON_NULL) Instant refusingSince,
            @JsonInclude(JsonInclude.Include.NON_NULL) Instant lastRefusal,
            Rates rates) {
    }

    /** Whether a target's queue accepts batches (R-STA-51). */
    public enum Admission {
        ACCEPTING, REFUSING
    }

    /**
     * The batches per second that a target's queue accepted and that the controller delivered, over the last {@code intervalMillis} (R-STA-52);
     * the rates are absent while {@code state} is {@code UNKNOWN}, until the controller has read the counters twice after its start or a purge.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Rates(State state, Double acceptedPerSecond, Double deliveredPerSecond, long intervalMillis) {

        public enum State {
            KNOWN, UNKNOWN
        }

        public static Rates of(org.keycloak.switchyard.proxy.queue.Rates rates, ClusterName target) {
            var accepted = rates.accepted(target);
            var delivered = rates.delivered(target);
            if (accepted.isEmpty() || delivered.isEmpty()) {
                return new Rates(State.UNKNOWN, null, null, rates.windowMillis(target));
            }
            return new Rates(State.KNOWN, accepted.getAsDouble(), delivered.getAsDouble(), rates.windowMillis(target));
        }
    }

    /**
     * The queue's spill of one target (R-STA-23, R-PRX-80): whether the spill is on, whether it spills, its spilled batches and their bytes, the bytes in memory,
     * and the fault of a spill with a record that could not be read, which stops the delivery until the controller
     * restarts, omitted without one.
     */
    public record Spill(boolean enabled, boolean spilling, long spilledBatches, long spilledBytes, long diskBytes, long memoryBytes,
            @JsonInclude(JsonInclude.Include.NON_NULL) org.keycloak.switchyard.proxy.queue.TargetStats.SpillFault fault) {
    }

    /**
     * The latest report of one node of the cluster (R-CAP-12, R-CAP-15): its name, capture state, the route it uses, whether its peer URL is configured
     * and whether it reaches the other cluster ({@code peerReachable}, absent until it checked),
     * its cache cluster and view, the cache clusters that share its database, when the proxy received the report, and whether the node has stopped reporting since (R-STA-28).
     */
    public record Node(String name, CaptureState captureState, CaptureRoute route, boolean peerConfigured, @JsonInclude(JsonInclude.Include.NON_NULL) Boolean peerReachable,
            @JsonInclude(JsonInclude.Include.ALWAYS) String cacheCluster,
            NodeReport.View view, List<NodeReport.CacheCluster> sharedDatabase, Instant receivedAt, boolean silent) {
    }
}
