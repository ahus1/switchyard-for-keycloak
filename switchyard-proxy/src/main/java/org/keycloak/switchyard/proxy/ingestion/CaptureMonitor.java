// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.PoolOptions;
import io.vertx.ext.web.client.HttpRequest;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.CaptureReport;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.ClusterVersions;
import org.keycloak.switchyard.proxy.common.HttpClients;
import org.keycloak.switchyard.proxy.common.ObservedCapture;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.routing.CutoverRun;

/**
 * Reads each cluster's capture report on the readiness tick and reports each answer to the {@link ReadinessMonitor} (R-CAP-8, R-DLV-11).
 * It sends nothing: the controller's {@link org.keycloak.switchyard.proxy.routing.RoutingDecisions} commit the capture state and the route on the clusters (R-PRX-157),
 * and recover them at the start (R-PRX-158).
 */
@ApplicationScoped
public class CaptureMonitor {

    private static final Logger LOG = Logger.getLogger(CaptureMonitor.class);
    private static final String PATH = "/realms/master/switchyard/capture";

    private static final class Cluster {
        volatile ObservedCapture observed = new ObservedCapture(null, false, "it has not answered on its capture endpoint yet");
        // the last queued read, so reads of one cluster never overlap
        Future<Void> tail = Future.succeededFuture();
    }

    private final Vertx vertx;
    private final SwitchyardConfig config;
    private final ReadinessMonitor readiness;
    private final ObjectMapper mapper;
    private final ClusterVersions versions;
    private final WebClient client;
    private final Map<ClusterName, Cluster> clusters = new EnumMap<>(ClusterName.class);
    private volatile boolean closed;

    @Inject
    CutoverRun cutoverRun;

    @Inject
    NodeReports nodeReports;

    @Inject
    public CaptureMonitor(Vertx vertx, SwitchyardConfig config, ReadinessMonitor readiness, ObjectMapper mapper,
            ClusterVersions versions) {
        this.vertx = vertx;
        this.config = config;
        this.readiness = readiness;
        this.mapper = mapper;
        this.versions = versions;
        var clientOptions = new WebClientOptions();
        this.client = WebClient.wrap(HttpClients.create(vertx, clientOptions, new PoolOptions(),
                config.connection().maxLifetime(), config.readiness().timeout()), clientOptions);
        for (ClusterName name : ClusterName.values()) {
            clusters.put(name, new Cluster());
        }
    }

    @PostConstruct
    public void start() {
        if (cutoverRun != null) {
            cutoverRun.observeCaptureRefresh(this::refreshReportsForCutover);
            if (nodeReports != null) {
                cutoverRun.observeRouteReports(route -> RouteHandover.unmet(route, true, this::observed, nodeReports::reports).routes());
            }
        }
        for (ClusterName name : insecureClusters(config)) {
            LOG.warnf(
                    "The URL of cluster %s (switchyard.clusters.%s.url) uses http, so the shared secret crosses the network in clear text; use https outside a test environment",
                    name, name.name().toLowerCase(Locale.ROOT));
        }
        for (ClusterName name : ClusterName.values()) {
            tick(name);
        }
    }

    public static List<ClusterName> insecureClusters(SwitchyardConfig config) {
        return Arrays.stream(ClusterName.values())
                .filter(name -> "http".equalsIgnoreCase(config.clusters().of(name).url().getScheme()))
                .toList();
    }

    @PreDestroy
    public void close() {
        closed = true;
        client.close();
    }

    public ObservedCapture observed(ClusterName cluster) {
        return clusters.get(cluster).observed;
    }

    /** Reads both capture reports within the readiness timeout, retaining the last observations when a call fails. */
    public void refreshReportsForCutover() {
        try {
            Future.all(Arrays.stream(ClusterName.values()).map(this::exchange).toList())
                    .toCompletionStage().toCompletableFuture()
                    .get(config.readiness().timeout().toMillis() + 1000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warnf("Interrupted while refreshing capture reports for a cutover; using the last observed reports");
        } catch (ExecutionException | TimeoutException e) {
            LOG.warnf("Cannot refresh capture reports for a cutover; using the last observed reports: %s", e.toString());
        }
    }

    private void tick(ClusterName name) {
        if (closed) {
            return;
        }
        exchange(name).onComplete(result -> {
            if (!closed) {
                vertx.setTimer(Math.max(1, config.readiness().interval().toMillis()), id -> tick(name));
            }
        });
    }

    /** Reads the report; completes without failing. The reads of one cluster run one after the other. */
    private Future<CaptureReport> exchange(ClusterName name) {
        Cluster cluster = clusters.get(name);
        synchronized (cluster) {
            Future<CaptureReport> queued = cluster.tail.transform(previous -> send(name));
            cluster.tail = queued.<Void>mapEmpty();
            return queued;
        }
    }

    /** Completes with the report that answered, or {@code null} when the exchange failed. */
    private Future<CaptureReport> send(ClusterName name) {
        Cluster cluster = clusters.get(name);
        String url = config.clusters().of(name).url().toString().replaceAll("/+$", "") + PATH;
        // R-STA-43: the node counts the outbox only up to one more than the backlog limit
        HttpRequest<Buffer> request = client.getAbs(url).addQueryParam("limit", Long.toString(config.drain().maxBacklog()));
        request.putHeader("Authorization", "Bearer " + config.secret()).timeout(config.readiness().timeout().toMillis());
        Future<io.vertx.ext.web.client.HttpResponse<Buffer>> response = request.send();
        return response.transform(result -> {
            CaptureReport report = null;
            String error = null;
            String problem = null;
            if (result.failed()) {
                error = result.cause().toString();
                problem = "it does not answer at " + url + " (" + result.cause().getMessage() + "); check that it runs and that the proxy reaches its URL";
            } else if (result.result().statusCode() != 200) {
                int status = result.result().statusCode();
                error = "HTTP " + status;
                problem = "its capture endpoint " + url + " answers HTTP " + status + "; " + switch (status) {
                    case 401 -> "the extension on the cluster has another secret than the proxy";
                    case 404 -> "the cluster runs without the Switchyard extension, or the URL does not lead to Keycloak";
                    default -> "Keycloak is starting, or the load balancer in front of it has no ready node";
                };
            } else {
                try {
                    report = mapper.readValue(result.result().bodyAsBuffer().getBytes(), CaptureReport.class);
                    if (report.record() == null || report.record().state() == null) {
                        report = null;
                        error = "report without a state";
                    }
                } catch (Exception e) {
                    error = "unreadable report: " + e;
                }
                if (report == null) {
                    problem = "its capture endpoint " + url + " answers with an " + (error.startsWith("unreadable") ? "unreadable report" : error)
                            + "; the extension's version may not match the proxy's";
                }
            }
            ObservedCapture before = cluster.observed;
            boolean answered = report != null;
            if (answered) {
                versions.record(name, result.result()::getHeader);
            }
            cluster.observed = new ObservedCapture(answered ? report : before.report(), answered, problem);
            // After the observation, so a listener that turns ready reads the report that made the cluster ready
            readiness.update(name, answered);
            if (answered != before.reachable()) {
                LOG.infof("Cluster %s %s", name, answered ? "answers on its capture endpoint" : "does not answer on its capture endpoint: " + error);
            } else if (!answered) {
                LOG.debugf("Cannot read the capture state of %s: %s", name, error);
            }
            return Future.succeededFuture(answered ? report : null);
        });
    }
}
