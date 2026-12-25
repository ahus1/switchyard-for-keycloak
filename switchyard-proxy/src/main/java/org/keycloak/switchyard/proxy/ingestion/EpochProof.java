// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.PoolOptions;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.CloneBarrierAnswer;
import org.keycloak.switchyard.common.CloneEvidence;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.HttpClients;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.queue.Deliverable;
import org.keycloak.switchyard.proxy.routing.RoutingDecisions;

/**
 * Follows the controller's established recording epoch in the routing decisions that the clusters store (R-ING-6, R-CAP-26, R-CAP-27, R-STA-42).
 * It learns the epoch's active source, the cluster whose database the standby is cloned from, and lets a cluster receive batches only once it records
 * the epoch with the source's clone-ready marker.
 * In the regular pass it steps the clone barrier, which polls the source's database and stores the marker once no older transaction is in progress,
 * and adopts a marker that the source already stores, for example after a restart.
 */
@ApplicationScoped
public class EpochProof {

    private static final Logger LOG = Logger.getLogger(EpochProof.class);
    static final String CLONE_BARRIER_PATH = "/realms/master/switchyard/clone-barrier";
    static final String CLONE_MARKER_PATH = "/realms/master/switchyard/clone-marker";

    @Inject
    RoutingDecisions decisions;

    @Inject
    ReadinessMonitor readiness;

    @Inject
    NodeReports nodeReports;

    @Inject
    Deliverable deliverable;

    @Inject
    Clock clock;

    @Inject
    Vertx vertx;

    @Inject
    SwitchyardConfig config;

    @Inject
    ObjectMapper mapper;

    private EpochGate gate;
    private CloneBarrier barrier;
    private volatile CloneBarrier.Readiness cloneReadiness;
    private volatile ClusterName activeSource;
    private volatile CaptureRecord sourceRecord;
    private volatile String observedEpoch;
    private volatile Instant wakeAt;
    private final Set<ClusterName> notEligible = ConcurrentHashMap.newKeySet();

    /** Starts following the epoch with the extension's clone routes; the controller role calls it before the routing decisions start. */
    public synchronized void follow() {
        if (barrier == null) {
            follow(new HttpDatabase());
        }
    }

    /** As {@link #follow()} with another view of the source's database, for tests. */
    synchronized void follow(CloneBarrier.Database database) {
        barrier = new CloneBarrier(clock, database);
        deliverable.use(gate());
        decisions.observeReads(this::observe);
    }

    /** Whether a cluster may receive batches: it is ready and proved that it belongs to the established epoch (R-ING-6). */
    public synchronized EpochGate gate() {
        if (gate == null) {
            gate = new EpochGate(readiness, decisions::establishedEpoch);
        }
        return gate;
    }

    /** How far the epoch's active source is from clone-ready, or {@code null} while no epoch is established or it is not known yet (R-STA-42). */
    public CloneBarrier.Readiness cloneReadiness() {
        return decisions.establishedEpoch() == null ? null : cloneReadiness;
    }

    /** Whether the epoch's active source may be cloned, or {@code null} while no epoch is established (R-STA-42). */
    public Boolean cloneReady() {
        if (decisions.establishedEpoch() == null) {
            return null;
        }
        CloneBarrier.Readiness current = cloneReadiness;
        return current != null && current.ready();
    }

    /**
     * Whether the cluster records the established epoch without the clone-ready marker of its active source, so it cannot take part in the epoch
     * until it is rebuilt from a new clone (R-STA-48); a cluster that did not answer keeps the last result.
     */
    public boolean notEligible(ClusterName cluster) {
        return notEligible.contains(cluster);
    }

    /** The cluster whose database the established epoch's standby is cloned from, or {@code null} while unknown. */
    public ClusterName activeSource() {
        return decisions.establishedEpoch() == null ? null : activeSource;
    }

    /**
     * Follows the fresh reads of a pass: the epoch's active source, the clusters that proved that they belong to the epoch, and, in a regular pass,
     * the clone barrier's next step. A cluster that did not answer keeps its proof, as readiness keeps delivery from it.
     */
    void observe(Map<ClusterName, Optional<CaptureRecord>> reads, boolean regular) {
        String epoch = decisions.establishedEpoch();
        EpochGate epochs = gate();
        if (epoch == null) {
            observedEpoch = null;
            activeSource = null;
            sourceRecord = null;
            cloneReadiness = null;
            notEligible.clear();
            for (ClusterName cluster : ClusterName.values()) {
                epochs.left(cluster);
            }
            return;
        }
        if (!epoch.equals(observedEpoch)) {
            // an epoch from the file at start counts the no-view wait from the controller's start, a wake in this lifetime from now (R-CAP-13)
            wakeAt = epoch.equals(decisions.epochAtStart()) ? null : clock.instant();
            observedEpoch = epoch;
            activeSource = null;
            sourceRecord = null;
            cloneReadiness = null;
            notEligible.clear();
        }
        reads.values().stream().flatMap(Optional::stream).filter(record -> epoch.equals(record.recordingEpoch()) && record.activeSource() != null)
                .findFirst().ifPresent(record -> activeSource = record.activeSource());
        ClusterName source = activeSource;
        if (source != null && reads.containsKey(source)) {
            sourceRecord = reads.get(source).filter(record -> epoch.equals(record.recordingEpoch())).orElse(null);
        }
        CaptureRecord evidence = sourceRecord;
        reads.forEach((cluster, read) -> {
            if (evidence != null && read.isPresent() && CloneEvidence.peerEligible(read.get(), evidence)) {
                epochs.joined(cluster, epoch);
            } else {
                epochs.left(cluster);
            }
            if (read.isPresent()) {
                if (notEligible(read.get(), evidence, epoch)) {
                    notEligible.add(cluster);
                } else {
                    notEligible.remove(cluster);
                }
            }
        });
        if (!regular || source == null) {
            return;
        }
        if (evidence != null && evidence.cloneMarker() != null) {
            cloneReadiness = barrier.adopt(epoch, evidence);
            return;
        }
        CloneBarrier.Readiness stepped = await(barrier.step(epoch, wakeAt, () -> nodeReports.reports(source)));
        if (stepped != null) {
            cloneReadiness = stepped;
        }
    }

    /** Whether {@code read} records {@code epoch} without the clone-ready marker of {@code evidence}, the active source's record, once that has one (R-STA-48). */
    static boolean notEligible(CaptureRecord read, CaptureRecord evidence, String epoch) {
        return evidence != null && evidence.cloneMarker() != null && read.state() == CaptureState.RECORDING && epoch.equals(read.recordingEpoch())
                && !CloneEvidence.peerEligible(read, evidence);
    }

    private CloneBarrier.Readiness await(CompletionStage<CloneBarrier.Readiness> stage) {
        try {
            return stage.toCompletableFuture().get(config.readiness().timeout().plusSeconds(1).toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException | TimeoutException e) {
            LOG.debugf("A step of the clone barrier did not complete: %s", e.toString());
            return null;
        }
    }

    /** The source's database over the extension's clone routes, with the shared secret (R-CAP-26). */
    private final class HttpDatabase implements CloneBarrier.Database {

        private final WebClient client;

        HttpDatabase() {
            var options = new WebClientOptions();
            client = WebClient.wrap(HttpClients.create(vertx, options, new PoolOptions(), config.connection().maxLifetime(), config.readiness().timeout()),
                    options);
        }

        @Override
        public CompletionStage<CloneBarrierAnswer> poll(String epoch) {
            return send(CLONE_BARRIER_PATH, epoch, null);
        }

        @Override
        public CompletionStage<CloneBarrierAnswer> mark(String epoch, String marker) {
            return send(CLONE_MARKER_PATH, epoch, marker);
        }

        private CompletionStage<CloneBarrierAnswer> send(String path, String epoch, String marker) {
            ClusterName cluster = activeSource;
            if (cluster == null) {
                return Future.<CloneBarrierAnswer>failedFuture(new IllegalStateException("the epoch's active source is not known yet")).toCompletionStage();
            }
            var request = client.postAbs(config.clusters().of(cluster).url().toString().replaceAll("/+$", "") + path).addQueryParam("epoch", epoch)
                    .putHeader("Authorization", "Bearer " + config.secret()).timeout(config.readiness().timeout().toMillis());
            if (marker != null) {
                request.addQueryParam("marker", marker);
            }
            return request.send().compose(response -> {
                if (response.statusCode() == 200 || response.statusCode() == 409) {
                    CloneBarrierAnswer answer = parse(response);
                    if (answer != null && answer.phase() != null) {
                        return Future.succeededFuture(answer);
                    }
                }
                return Future.<CloneBarrierAnswer>failedFuture(new IllegalStateException("the clone route " + path + " of " + cluster + " answered HTTP "
                        + response.statusCode()));
            }).toCompletionStage();
        }

        private CloneBarrierAnswer parse(HttpResponse<Buffer> response) {
            try {
                return response.body() == null ? null : mapper.readValue(response.body().getBytes(), CloneBarrierAnswer.class);
            } catch (Exception e) {
                return null;
            }
        }
    }
}
