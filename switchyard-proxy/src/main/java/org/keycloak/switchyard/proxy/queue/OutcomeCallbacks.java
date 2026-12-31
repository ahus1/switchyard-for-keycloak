// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.PoolOptions;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.LogValues;
import org.keycloak.switchyard.common.ObligationOutcomes;
import org.keycloak.switchyard.proxy.common.HttpClients;
import org.keycloak.switchyard.proxy.common.RateLimitedLog;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.queue.OutcomeLedger.AttemptKey;
import org.keycloak.switchyard.proxy.queue.OutcomeLedger.AttemptOutcome;

/**
 * Reports the settled outcomes of the ledger to their source cluster, which frees their slots once it stored them (R-DLV-28, R-DLV-31, R-DLV-32, D-376).
 * One thread per source sends one bounded call at a time, for one realm and recording epoch, while the source is ready; a call that does not reach the
 * source is sent again after a backoff, never by delivering the batch again.
 * A source that refuses the outcomes for good, as malformed or for a realm it does not have, cannot store them in any later call, so they are dropped
 * with an error, and the source sends their groups again once it gives up waiting.
 */
public final class OutcomeCallbacks {

    /** The attempts one call reports at most. */
    static final int MAX_ATTEMPTS = 500;
    private static final Logger LOG = Logger.getLogger(OutcomeCallbacks.class);

    /** What became of a call (R-MET-24). */
    public enum Outcome {
        STORED, RETRIED, DROPPED
    }

    private final Vertx vertx;
    private final SwitchyardConfig config;
    private final OutcomeLedger ledger;
    private final SwitchyardEventStore store;
    private final ReadinessMonitor readiness;
    private final ObjectMapper mapper;
    private final Map<ClusterName, Run> runs = new EnumMap<>(ClusterName.class);
    private final RateLimitedLog failureLog = new RateLimitedLog(LOG);
    private WebClient client;
    private volatile boolean closed;

    public OutcomeCallbacks(Vertx vertx, SwitchyardConfig config, OutcomeLedger ledger, SwitchyardEventStore store, ReadinessMonitor readiness,
            ObjectMapper mapper) {
        this.vertx = vertx;
        this.config = config;
        this.ledger = ledger;
        this.store = store;
        this.readiness = readiness;
        this.mapper = mapper;
        for (ClusterName source : ClusterName.values()) {
            runs.put(source, new Run(source));
        }
    }

    public void start() {
        var options = new WebClientOptions();
        client = WebClient.wrap(HttpClients.create(vertx, options, new PoolOptions().setHttp1MaxSize(1), config.connection().maxLifetime(),
                config.delivery().requestTimeout()), options);
        ledger.onOutcome(this::wake);
        readiness.onReady(this::wake);
        for (Run run : runs.values()) {
            run.thread.start();
        }
    }

    public void close() {
        closed = true;
        for (Run run : runs.values()) {
            run.thread.interrupt();
        }
        for (Run run : runs.values()) {
            try {
                run.thread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (client != null) {
            client.close();
        }
    }

    /** Asks for a pass of the source's thread now, rather than at its next poll. */
    public void wake(ClusterName source) {
        runs.get(source).wake.release();
    }

    /** The calls to the source, by outcome. */
    public long calls(ClusterName source, Outcome outcome) {
        return runs.get(source).counts.get(outcome).get();
    }

    private final class Run implements Runnable {
        final ClusterName source;
        final Thread thread;
        final Semaphore wake = new Semaphore(0);
        final Map<Outcome, AtomicLong> counts = new EnumMap<>(Outcome.class);
        int failures;
        long notBefore = System.nanoTime();

        Run(ClusterName source) {
            this.source = source;
            for (Outcome outcome : Outcome.values()) {
                counts.put(outcome, new AtomicLong());
            }
            this.thread = new Thread(this, "outcome-callbacks-" + source);
            this.thread.setDaemon(true);
        }

        @Override
        public void run() {
            try {
                while (!closed) {
                    try {
                        pass();
                    } catch (InterruptedException e) {
                        throw e;
                    } catch (RuntimeException e) {
                        LOG.errorf(e, "The outcome callbacks to cluster %s failed unexpectedly", source);
                    }
                    long wait = Math.max(1, Math.min(config.delivery().pollInterval().toMillis(), TimeUnit.NANOSECONDS.toMillis(notBefore - System.nanoTime())));
                    if (wake.tryAcquire(wait, TimeUnit.MILLISECONDS)) {
                        wake.drainPermits();
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        /** Sends calls until no outcome waits, the source is not ready, or a call has to wait for its retry. */
        void pass() throws InterruptedException {
            while (!closed && readiness.isReady(source) && System.nanoTime() - notBefore >= 0) {
                List<AttemptOutcome> taken = ledger.take(source, MAX_ATTEMPTS);
                if (taken.isEmpty()) {
                    return;
                }
                List<AttemptKey> keys = taken.stream().map(AttemptOutcome::attempt).toList();
                AttemptKey first = keys.getFirst();
                int status = post(first, taken);
                if (status / 100 == 2) {
                    failures = 0;
                    ledger.acknowledged(keys);
                    counts.get(Outcome.STORED).incrementAndGet();
                } else if (status == 400 || status == 404) {
                    failures = 0;
                    ledger.acknowledged(keys);
                    counts.get(Outcome.DROPPED).incrementAndGet();
                    LOG.errorf("Cluster %s refused the outcomes of %d attempts of realm %s with HTTP %d; it sends their changes again once it stops waiting for them",
                            source, keys.size(), LogValues.quote(first.realm(), 64), status);
                } else {
                    failures++;
                    ledger.unsent(keys);
                    counts.get(Outcome.RETRIED).incrementAndGet();
                    Duration backoff = backoff(failures);
                    String kind = status < 0 ? "an error" : "HTTP " + status;
                    if (!failureLog.warn(source + " outcomes " + kind, "The outcome callback to cluster %s failed with %s, retrying in %d ms", source, kind,
                            backoff.toMillis())) {
                        LOG.debugf("The outcome callback to cluster %s failed with %s, retrying in %s", source, kind, backoff);
                    }
                    notBefore = System.nanoTime() + backoff.toNanos();
                    return;
                }
            }
        }

        /** The status of the source's answer, or -1 when none came. */
        private int post(AttemptKey first, List<AttemptOutcome> taken) throws InterruptedException {
            try {
                List<ObligationOutcomes.Attempt> attempts = taken.stream()
                        .map(outcome -> new ObligationOutcomes.Attempt(outcome.attempt().attemptId(), outcome.failures(), outcome.listed()))
                        .toList();
                byte[] body = mapper.writeValueAsBytes(new ObligationOutcomes(source, first.realm(), first.recordingEpoch(), attempts, store.accepting(source.peer())));
                String realm = URLEncoder.encode(first.realm(), StandardCharsets.UTF_8).replace("+", "%20");
                String url = config.clusters().of(source).url().toString().replaceAll("/+$", "") + "/realms/" + realm + "/switchyard/outcomes";
                HttpResponse<Buffer> response = client.postAbs(url)
                        .putHeader("Authorization", "Bearer " + config.secret())
                        .putHeader("Content-Type", "application/json")
                        .timeout(config.delivery().requestTimeout().toMillis())
                        .sendBuffer(Buffer.buffer(body))
                        .toCompletionStage().toCompletableFuture().get();
                return response.statusCode();
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                LOG.debugf(e, "The outcome callback to cluster %s failed", source);
                return -1;
            }
        }

        private Duration backoff(int attempt) {
            Duration max = config.delivery().maxBackoff();
            Duration delay = config.delivery().initialBackoff();
            for (int i = 1; i < attempt && delay.compareTo(max) < 0; i++) {
                delay = delay.multipliedBy(2);
            }
            return delay.compareTo(max) > 0 ? max : delay;
        }
    }
}
