// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.BiConsumer;
import java.util.function.DoubleSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.state.ProxyMembership.Outcome;

/**
 * The proxy's side of the controller protocol (feature 027, R-PRX-117 to R-PRX-123, R-PRX-131, R-PRX-116): it obtains a counter, registers, opens a polling
 * session and then keeps one long poll in flight, replacing the {@link ProxySnapshot} atomically with each response.
 * A poll reports the version and in-flight counts of the snapshot installed at that moment, so a version is acknowledged only after it was applied.
 * The first snapshot makes the proxy {@link #ready()}; an established proxy keeps its last snapshot, with its rules, while the controller is unreachable.
 * The snapshot lives in a {@link LocalAdmission}, which publishes it, admits requests and samples the counts under one lock; routing does not read it yet,
 * and no listener, worker or route starts the client.
 * <p>
 * At most one network operation is unsettled at any time: a timeout, {@link #close()} or {@link #depart(Duration)} cancels the operation, and the next one starts only
 * after the transport has settled the cancelled one, so a transport that is slow to cancel delays the next poll rather than overlapping it.
 * The result of a cancelled operation is discarded.
 * All steps run one at a time on a trampoline, so a transport that completes at once cannot make the client recurse, and an exception from the transport or
 * from decoding a reply is a failed attempt that is retried, never a stalled state machine.
 * The transport, scheduler, clock and jitter are injected.
 * <p>
 * Every desired state must say whether the controller is shutting down (feature 038, R-PRX-145, R-PRX-146); the client applies a marked state first and
 * sends the next poll, which acknowledges it, about five seconds later with the usual jitter, instead of at once.
 */
public final class ControllerClient {

    /** The answer of a call. */
    public record Reply(int status, String body) {
    }

    /**
     * Sends an authenticated {@code POST}.
     * The returned operation settles exactly once, with a reply or exceptionally, also after a failure to connect or to answer within {@code responseTimeout}.
     * {@link Operation#cancel()} ends the operation and settles it promptly; the client starts no further call before it has settled.
     */
    public interface Transport {
        Operation post(String path, String body, Duration connectTimeout, Duration responseTimeout);

        /** As {@link #post(String, String, Duration, Duration)} with more request headers, such as {@code traceparent}; a transport that ignores them sends none. */
        default Operation post(String path, String body, Map<String, String> headers, Duration connectTimeout, Duration responseTimeout) {
            return post(path, body, connectTimeout, responseTimeout);
        }
    }

    /** One call in progress. */
    public interface Operation {
        CompletionStage<Reply> result();

        void cancel();
    }

    public interface Scheduler {
        Cancellable schedule(Duration delay, Runnable task);
    }

    public interface Cancellable {
        void cancel();
    }

    /** The timeouts and retry intervals; the response timeout of a poll exceeds the controller's long poll so an idle poll is no failure. */
    public record Timing(Duration connectTimeout, Duration callTimeout, Duration pollTimeout, Duration drainRetry, Duration maxBackoff) {

        public static final Timing DEFAULT = new Timing(Duration.ofSeconds(1), Duration.ofSeconds(5), Duration.ofSeconds(15), Duration.ofSeconds(1),
                Duration.ofSeconds(10));

        public Timing {
            if (pollTimeout.compareTo(ControllerProtocol.LONG_POLL) <= 0) {
                throw new IllegalArgumentException("the poll timeout must exceed the long poll");
            }
        }
    }

    public enum Phase {
        IDLE, COUNTER, REGISTER, SESSION, POLL, LEAVING,
        /** The controller refused this incarnation for good, as a prior, closed or fenced one; the snapshot stays but polling stopped. */
        REJECTED,
        STOPPED
    }

    private static final Logger LOG = Logger.getLogger(ControllerClient.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int IMMEDIATE_RESETS = 2;
    private static final double JITTER_SPREAD = 0.4;
    private static final Duration SHUTDOWN_POLL_DELAY = Duration.ofSeconds(5);
    /** Longest drain time taken from a reply, so that its deadline cannot overflow the monotonic clock. */
    private static final long MAX_DRAIN_MILLIS = Long.MAX_VALUE / 4 / 1_000_000;

    private static final class Active {
        final Phase phase;
        Operation operation;
        Cancellable watchdog;
        boolean abandoned;

        Active(Phase phase) {
            this.phase = phase;
        }
    }

    private final String instanceId;
    private final String incarnationId;
    private final String ownVersion;
    private final Transport transport;
    private final Scheduler scheduler;
    private final DoubleSupplier jitter;
    private final Timing timing;
    private final LocalAdmission admission;
    private final Function<ProxySnapshot, ProxySnapshot> prepareSnapshot;
    private final BiConsumer<ProxySnapshot, ProxySnapshot> afterPublish;

    private final ArrayDeque<Runnable> queue = new ArrayDeque<>();
    private boolean running;

    private volatile boolean connected;
    private volatile Phase phase = Phase.IDLE;
    private volatile boolean holdBypass;
    private volatile Supplier<ProxyCounters> counters = () -> null;
    private long recoveries;
    private volatile CompletableFuture<Boolean> departed;

    // the fields below are touched only by the trampoline
    private Active active;
    private boolean deferred;
    private Object retryToken;
    private Cancellable retry;
    private long observedRegistration;
    private long counter;
    private long registration;
    private long session;
    private long sampleCounter;
    private int failures;
    private int resets;
    private Supplier<Duration> departRemaining = () -> Duration.ZERO;
    private Cancellable departDeadline;
    private boolean reportNothingApplied;
    // what the log already told, so that a repeated registration, session or failure adds no line
    private boolean lossLogged;
    private long loggedRegistration;
    private long loggedSession;
    private long invalidRulesVersion = -1;
    // the hash of the rules whose text the controller has from this session, and the one the poll in flight carries; the text is sent only while the controller lacks it
    private String rulesAcknowledged;
    private String rulesSent;

    /**
     * @param admission holds the applied snapshot and the in-flight counts under one lock, and the monotonic clock that stamps a received countdown
     * @param jitter   returns values in {@code [0, 1)}
     */
    public ControllerClient(String instanceId, String incarnationId, String ownVersion, Transport transport, Scheduler scheduler,
            DoubleSupplier jitter, Timing timing, LocalAdmission admission) {
        this(instanceId, incarnationId, ownVersion, transport, scheduler, jitter, timing, admission, snapshot -> {
            if (snapshot.rules() != null || snapshot.rulesHash() != null) {
                throw new IllegalStateException("no rules validator");
            }
            return snapshot;
        }, (old, next) -> {
        });
    }

    /** Sets what each poll reports of the proxy's own counts; the default reports none. */
    public void counters(Supplier<ProxyCounters> sampler) {
        this.counters = Objects.requireNonNull(sampler);
    }

    /** The preparer validates and attaches the parsed rules; the publication hook resets warning throttles for a reload. */
    public ControllerClient(String instanceId, String incarnationId, String ownVersion, Transport transport, Scheduler scheduler,
            DoubleSupplier jitter, Timing timing, LocalAdmission admission,
            Function<ProxySnapshot, ProxySnapshot> prepareSnapshot, BiConsumer<ProxySnapshot, ProxySnapshot> afterPublish) {
        this.instanceId = Objects.requireNonNull(instanceId);
        this.incarnationId = Objects.requireNonNull(incarnationId);
        this.ownVersion = Objects.requireNonNull(ownVersion);
        this.transport = Objects.requireNonNull(transport);
        this.scheduler = Objects.requireNonNull(scheduler);
        this.jitter = Objects.requireNonNull(jitter);
        this.timing = Objects.requireNonNull(timing);
        this.admission = Objects.requireNonNull(admission);
        this.prepareSnapshot = Objects.requireNonNull(prepareSnapshot);
        this.afterPublish = Objects.requireNonNull(afterPublish);
    }

    /** The latest applied snapshot, or {@code null} until the first configuration has been applied. */
    public ProxySnapshot snapshot() {
        return admission.snapshot();
    }

    /** Whether the first configuration has been applied (R-PRX-121). */
    public boolean ready() {
        return admission.snapshot() != null;
    }

    /** Whether the latest poll succeeded; false before the first one and after a failed one. */
    public boolean connected() {
        return connected;
    }

    /** Whether an established proxy has lost contact and serves its last snapshot (R-PRX-122). */
    public boolean isolated() {
        return admission.snapshot() != null && !connected;
    }

    public Phase phase() {
        return phase;
    }

    /** Whether the controller is established as unreachable, so that holds are not asked for (R-PRX-135); only an applied poll clears it. */
    public boolean holdBypassed() {
        return holdBypass;
    }

    /** The number of applied polls, which a hold call reads before it starts and passes back with a connectivity failure. */
    public synchronized long recoveries() {
        return recoveries;
    }

    /** Establishes the bypass after a hold call failed to reach the controller, unless a poll was applied since the call started at {@code observed}. */
    public synchronized void controllerUnreachable(long observed) {
        if (observed == recoveries) {
            holdBypass = true;
        }
    }

    /** Begins registering; does nothing after the first call. */
    public void start() {
        submit(() -> {
            if (phase != Phase.IDLE) {
                return;
            }
            phase = Phase.COUNTER;
            begin();
        });
    }

    /** Stops polling without telling the controller and cancels the operation in progress; the snapshot stays. */
    public void close() {
        submit(() -> {
            stop(phase == Phase.REJECTED ? Phase.REJECTED : Phase.STOPPED);
            CompletableFuture<Boolean> future = departed;
            if (future != null) {
                future.complete(false);
            }
        });
    }

    /**
     * Cancels the poll and any scheduled retry and tells the controller this incarnation is leaving, retrying failures until it answers or {@code budget} has passed (R-PRX-147).
     * The budget covers waiting for the cancelled operation to settle, every attempt with its timeouts and every pause between attempts, and nothing waits beyond it.
     * Completes with whether the controller recorded the departure; the caller invokes it after its in-flight requests ended.
     * A nonpositive budget, a refusal of the incarnation, a budget that runs out and a {@link #close()} complete it with {@code false}.
     * An attempt that timed out may still have reached the controller, so {@code false} does not prove that the departure was not recorded.
     */
    public CompletableFuture<Boolean> depart(Duration budget) {
        long start = admission.nanoTime();
        return depart(() -> Duration.ofNanos(Math.max(0, saturatedNanos(budget) - Math.max(0, admission.nanoTime() - start))));
    }

    /**
     * As {@link #depart(Duration)} with one deadline that the caller fixed earlier: {@code remaining} reports the time left against it, never negative, and every check of the client asks it,
     * so time that passed before the call, for example in the caller's setup, is not given back.
     */
    public CompletableFuture<Boolean> depart(Supplier<Duration> remaining) {
        CompletableFuture<Boolean> future;
        synchronized (this) {
            if (departed != null) {
                return departed;
            }
            future = new CompletableFuture<>();
            departed = future;
        }
        submit(() -> {
            if (registration == 0 || phase == Phase.REJECTED || phase == Phase.STOPPED || remaining.get().compareTo(Duration.ZERO) <= 0) {
                stop(phase == Phase.REJECTED ? Phase.REJECTED : Phase.STOPPED);
                future.complete(false);
                return;
            }
            departRemaining = remaining;
            cancelTimers();
            abandonActive();
            phase = Phase.LEAVING;
            Duration left = departureRemaining();
            if (left.isZero()) {
                finished(false).run();
                return;
            }
            try {
                departDeadline = scheduler.schedule(left, () -> submit(this::departureTimedOut));
            } catch (RuntimeException e) {
                stop(Phase.STOPPED);
                future.complete(false);
                return;
            }
            begin();
        });
        return future;
    }

    private static long saturatedNanos(Duration duration) {
        try {
            return duration.toNanos();
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        }
    }

    /** The time left of the departure's budget, never negative. */
    private Duration departureRemaining() {
        Duration left = departRemaining.get();
        return left.isNegative() ? Duration.ZERO : left;
    }

    private void departureTimedOut() {
        if (phase != Phase.LEAVING) {
            return;
        }
        finished(false).run();
    }

    private void submit(Runnable task) {
        synchronized (queue) {
            queue.add(task);
            if (running) {
                return;
            }
            running = true;
        }
        while (true) {
            Runnable next;
            synchronized (queue) {
                next = queue.poll();
                if (next == null) {
                    running = false;
                    return;
                }
            }
            try {
                next.run();
            } catch (RuntimeException e) {
                // a task guards its own risky steps; a failure here must not stop the queue
            }
        }
    }

    private void stop(Phase to) {
        cancelTimers();
        if (departDeadline != null) {
            departDeadline.cancel();
            departDeadline = null;
        }
        abandonActive();
        deferred = false;
        phase = to;
    }

    private void cancelTimers() {
        retryToken = null;
        if (retry != null) {
            retry.cancel();
            retry = null;
        }
    }

    private void abandonActive() {
        Active a = active;
        if (a == null || a.abandoned) {
            return;
        }
        a.abandoned = true;
        if (a.watchdog != null) {
            a.watchdog.cancel();
        }
        if (a.operation != null) {
            try {
                a.operation.cancel();
            } catch (RuntimeException e) {
                // the operation settles or never does; the client waits for it either way
            }
        }
    }

    private void begin() {
        if (phase == Phase.IDLE || phase == Phase.REJECTED || phase == Phase.STOPPED) {
            return;
        }
        if (active != null) {
            deferred = true;
            return;
        }
        String path;
        String body;
        Duration timeout = timing.callTimeout();
        Duration connectTimeout = timing.connectTimeout();
        if (phase == Phase.LEAVING) {
            Duration remaining = departureRemaining();
            if (remaining.isZero()) {
                finished(false).run();
                return;
            }
            timeout = timeout.compareTo(remaining) < 0 ? timeout : remaining;
            connectTimeout = connectTimeout.compareTo(remaining) < 0 ? connectTimeout : remaining;
        }
        try {
            ObjectNode node = MAPPER.createObjectNode().put("instanceId", instanceId).put("incarnationId", incarnationId);
            switch (phase) {
                case COUNTER -> {
                    path = ControllerProtocol.COUNTER_PATH;
                    node.put("observedRegistration", observedRegistration);
                }
                case REGISTER -> {
                    path = ControllerProtocol.REGISTER_PATH;
                    node.put("counter", counter);
                }
                case SESSION -> path = ControllerProtocol.SESSION_PATH;
                case POLL -> {
                    path = ControllerProtocol.POLL_PATH;
                    timeout = timing.pollTimeout();
                    LocalAdmission.Reading reading = admission.sample(reportNothingApplied);
                    node.put("session", session).put("sampleCounter", ++sampleCounter);
                    if (reading.appliedVersion() == null) {
                        node.putNull("appliedVersion");
                    } else {
                        node.put("appliedVersion", reading.appliedVersion());
                    }
                    AppliedState state = reading.applied();
                    if (state == null) {
                        node.putNull("applied");
                        rulesSent = null;
                    } else {
                        node.set("applied", appliedNode(state, rulesAcknowledged));
                        rulesSent = state.rulesHash();
                    }
                    reportNothingApplied = false;
                    ObjectNode counts = node.putObject("inFlight");
                    for (Map.Entry<String, Long> e : reading.inFlight().entrySet()) {
                        counts.put(e.getKey(), e.getValue());
                    }
                    ProxyCounters sampled = counters.get();
                    if (sampled != null) {
                        node.set("counters", sampled.toJson(MAPPER));
                    }
                }
                case LEAVING -> {
                    path = ControllerProtocol.DEPART_PATH;
                    node.put("registrationCounter", registration);
                }
                default -> {
                    return;
                }
            }
            body = node.toString();
        } catch (RuntimeException e) {
            failed(phase, "cannot build the request: " + e.getClass().getSimpleName()).run();
            return;
        }
        Active a = new Active(phase);
        active = a;
        try {
            a.watchdog = scheduler.schedule(timeout, () -> submit(() -> timedOut(a)));
            a.operation = transport.post(path, body, connectTimeout, timeout);
            a.operation.result().whenComplete((reply, error) -> submit(() -> settled(a, reply, error)));
        } catch (RuntimeException e) {
            submit(() -> settled(a, null, e));
        }
    }

    /** The {@code applied} member of a poll; the rules' text goes along only while the controller lacks it and only up to the protocol's limit. */
    static ObjectNode appliedNode(AppliedState state, String rulesAcknowledged) {
        ObjectNode applied = MAPPER.createObjectNode().put("mode", state.mode().name()).put("frozen", state.frozen());
        if (state.rulesHash() != null) {
            applied.put("rulesHash", state.rulesHash());
            if (state.rules() != null && !state.rulesHash().equals(rulesAcknowledged)
                    && state.rules().getBytes(StandardCharsets.UTF_8).length <= ControllerProtocol.MAX_RULES_BYTES) {
                applied.put("rules", state.rules());
            }
        }
        return applied;
    }

    private void timedOut(Active a) {
        if (active != a || a.abandoned) {
            return;
        }
        abandonActive();
        failed(a.phase, "no reply within " + (a.phase == Phase.POLL ? timing.pollTimeout() : timing.callTimeout()).toMillis() + " ms").run();
    }

    private void settled(Active a, Reply reply, Throwable error) {
        if (active == a) {
            active = null;
        }
        if (a.watchdog != null) {
            a.watchdog.cancel();
        }
        if (a.abandoned) {
            if (deferred && active == null) {
                deferred = false;
                begin();
            }
            return;
        }
        a.abandoned = true;
        if (phase == Phase.LEAVING && departureRemaining().isZero()) {
            finished(false).run();
            return;
        }
        Runnable after;
        try {
            after = error != null ? failed(a.phase, error.toString()) : reply == null ? failed(a.phase, "no reply") : answered(a.phase, reply);
        } catch (RuntimeException e) {
            after = failed(a.phase, "unexpected " + e.getClass().getSimpleName());
        }
        after.run();
        if (deferred && active == null) {
            deferred = false;
            begin();
        }
    }

    private Runnable answered(Phase sent, Reply reply) {
        if (reply.status() == 200) {
            JsonNode body = parse(reply.body());
            if (body == null) {
                return failed(sent, "unreadable reply");
            }
            return switch (sent) {
                case POLL -> applied(body);
                case LEAVING -> finished(true);
                default -> advanced(sent, body);
            };
        }
        if (reply.status() != 409) {
            return failed(sent, "HTTP status " + reply.status());
        }
        JsonNode body = parse(reply.body());
        Outcome outcome = body == null ? null : outcome(body.path("outcome").asText());
        JsonNode value = body == null ? null : body.path("value");
        if (outcome == null || !value.isIntegralNumber() || !value.canConvertToLong() || value.asLong() < 0) {
            return failed(sent, "unreadable refusal");
        }
        return refused(sent, outcome, value.asLong());
    }

    private Runnable advanced(Phase sent, JsonNode body) {
        JsonNode value = body.path("value");
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.asLong() < 1 || (sent == Phase.REGISTER && value.asLong() != counter)) {
            return failed(sent, "unexpected reply value");
        }
        failures = 0;
        switch (sent) {
            case COUNTER -> {
                counter = value.asLong();
                phase = Phase.REGISTER;
            }
            case REGISTER -> {
                registration = counter;
                phase = Phase.SESSION;
                if (registration != loggedRegistration) {
                    loggedRegistration = registration;
                    LOG.infof("Registered %s with the controller as registration counter %d", identity(), registration);
                }
            }
            default -> {
                session = value.asLong();
                rulesAcknowledged = null;
                phase = Phase.POLL;
                if (session != loggedSession) {
                    loggedSession = session;
                    LOG.infof("Opened polling session %d of %s with the controller", session, identity());
                }
            }
        }
        return this::begin;
    }

    private Runnable refused(Phase sent, Outcome outcome, long value) {
        if (sent == Phase.LEAVING && outcome != Outcome.CLOSED) {
            LOG.warnf("The controller refused the departure of %s as %s and will not record it; it keeps no confirmed departure for this incarnation", identity(), outcome);
        }
        switch (outcome) {
            case PRIOR_INCARNATION, CLOSED, FENCED -> {
                if (sent == Phase.LEAVING) {
                    return finished(outcome == Outcome.CLOSED);
                }
                cancelTimers();
                phase = Phase.REJECTED;
                connected = false;
                ProxySnapshot serving = admission.snapshot();
                LOG.errorf("The controller permanently refused %s while %s: this incarnation is %s, so it stops polling and %s; "
                        + "restart the proxy to register a new incarnation and %s, and verify the instance is stopped and report it as fenced to clean up its membership "
                        + "if it should stay gone", identity(), sent, refusal(outcome),
                        serving == null ? "has no applied configuration, so it stays not ready" : "keeps serving its last applied configuration",
                        serving == null ? "let it join and become ready" : "restore its updates");
                return () -> {
                };
            }
            case STALE -> {
                if (sent == Phase.COUNTER) {
                    observedRegistration = value;
                    return reset(Phase.COUNTER);
                }
                if (sent == Phase.POLL) {
                    sampleCounter = Math.max(sampleCounter, value);
                    return reset(Phase.POLL);
                }
                if (sent == Phase.LEAVING) {
                    return finished(false);
                }
                return reset(Phase.COUNTER);
            }
            case NOT_ISSUED, UNKNOWN_MEMBER -> {
                if (sent == Phase.LEAVING) {
                    return finished(false);
                }
                observedRegistration = 0;
                return reset(Phase.COUNTER);
            }
            case NO_SESSION -> {
                return reset(Phase.SESSION);
            }
            case INVALID_VERSION -> {
                // the controller's version is below what this proxy applied, as after it lost its state: report that nothing is applied (a null version, which acknowledges nothing),
                // keep serving the snapshot, and apply the controller's current state from the answer (R-PRX-123); the controller then waits for this proxy
                if (sent != Phase.POLL) {
                    return failed(sent, "refused as " + outcome);
                }
                reportNothingApplied = true;
                return reset(Phase.POLL);
            }
            default -> {
                return failed(sent, "refused as " + outcome);
            }
        }
    }

    private static String refusal(Outcome outcome) {
        return switch (outcome) {
            case PRIOR_INCARNATION -> "a prior incarnation, as a newer one of the instance registered";
            case CLOSED -> "closed, as it departed";
            default -> "fenced";
        };
    }

    private String identity() {
        return "proxy " + instanceId + " (incarnation " + incarnationId + ", version " + ownVersion + ")";
    }

    /** Moves back to an earlier step for a controller that forgot the proxy or its session, at once the first times and with a delay if it repeats. */
    private Runnable reset(Phase next) {
        phase = next;
        if (++resets <= IMMEDIATE_RESETS) {
            return this::begin;
        }
        return delayed(retryDelay());
    }

    private Runnable failed(Phase sent, String reason) {
        if (sent != Phase.LEAVING && !lossLogged) {
            lossLogged = true;
            ProxySnapshot serving = admission.snapshot();
            LOG.warnf("The proxy cannot complete its call to the controller: %s, phase %s, %s; the call is retried until the controller answers, and a proxy with an applied configuration keeps serving it. %s",
                    identity(), sent, reason, serving == null ? "No configuration is applied yet"
                            : "Serving mode " + serving.mode() + ", desired state version " + serving.version() + " of controller version " + serving.controllerVersion());
        }
        if (sent == Phase.LEAVING) {
            return delayed(departureRetryDelay());
        } else if (sent == Phase.POLL) {
            connected = false;
            synchronized (this) {
                holdBypass = true;
            }
        }
        failures++;
        return delayed(retryDelay());
    }

    private Runnable finished(boolean recorded) {
        stop(Phase.STOPPED);
        CompletableFuture<Boolean> future = departed;
        return () -> {
            if (future != null) {
                future.complete(recorded);
            }
        };
    }

    private Runnable delayed(Duration delay) {
        return () -> {
            if (phase == Phase.REJECTED || phase == Phase.STOPPED || retryToken != null) {
                return;
            }
            Object token = new Object();
            retryToken = token;
            try {
                retry = scheduler.schedule(delay, () -> submit(() -> {
                    if (retryToken != token) {
                        return;
                    }
                    retryToken = null;
                    retry = null;
                    begin();
                }));
            } catch (RuntimeException e) {
                retryToken = null;
                throw e;
            }
        };
    }

    /** About a second during a drain or its closing step (R-PRX-131), otherwise a backoff up to the maximum, each with jitter and never above the maximum. */
    Duration retryDelay() {
        ProxySnapshot applied = admission.snapshot();
        long baseNanos;
        if (applied != null && (applied.mode().draining() || applied.closing())) {
            baseNanos = timing.drainRetry().toNanos();
        } else {
            long exponent = Math.min(Math.max(failures, 1) - 1, 20);
            baseNanos = Math.min(timing.maxBackoff().toNanos(), timing.drainRetry().toNanos() << exponent);
        }
        return Duration.ofNanos(Math.min(timing.maxBackoff().toNanos(), (long) (baseNanos * jitterFactor())));
    }

    /** About a second with jitter between departure attempts, as a departure has little time and no backoff; the budget ends the attempts, not a count. */
    private Duration departureRetryDelay() {
        Duration remaining = departureRemaining();
        Duration jittered = Duration.ofNanos((long) (timing.drainRetry().toNanos() * jitterFactor()));
        return jittered.compareTo(remaining) < 0 ? jittered : remaining;
    }

    /** The delay before the poll that follows a shutdown-marked answer: about five seconds with the retries' jitter, so that proxies do not reconnect in step (R-PRX-146). */
    Duration shutdownPollDelay() {
        return Duration.ofNanos((long) (SHUTDOWN_POLL_DELAY.toNanos() * jitterFactor()));
    }

    private double jitterFactor() {
        return 1 - JITTER_SPREAD / 2 + JITTER_SPREAD * Math.min(Math.max(jitter.getAsDouble(), 0), 0.999999);
    }

    private Runnable applied(JsonNode body) {
        JsonNode shuttingDown = body.path("controllerShuttingDown");
        if (!shuttingDown.isBoolean()) {
            return failed(Phase.POLL, "invalid desired state");
        }
        ProxySnapshot next = snapshotOf(body, admission.nanoTime());
        if (next == null) {
            return failed(Phase.POLL, "invalid desired state");
        }
        try {
            next = Objects.requireNonNull(prepareSnapshot.apply(next));
        } catch (RuntimeException e) {
            if (invalidRulesVersion != next.version()) {
                invalidRulesVersion = next.version();
                LOG.errorf("The proxy refuses version %d of the desired state and keeps its installed rules, as the rules it received are invalid (%s); "
                        + "correct the rules file of the controller, whose log names the error, and reload it", next.version(), e.getClass().getSimpleName());
            }
            return failed(Phase.POLL, "invalid rules in desired state version " + next.version());
        }
        if ((next.rules() == null) != (next.rulesHash() == null)
                || (next.rules() != null && next.installedRules() == null)) {
            return failed(Phase.POLL, "invalid rules in desired state version " + next.version());
        }
        ProxySnapshot previous = admission.snapshot();
        rulesAcknowledged = rulesSent;
        admission.publish(next, afterPublish);
        synchronized (this) {
            recoveries++;
            holdBypass = false;
        }
        connected = true;
        failures = 0;
        resets = 0;
        if (previous == null) {
            LOG.infof("Applied the first configuration of the controller for %s: desired state version %d, controller version %s, mode %s, capture state %s",
                    identity(), next.version(), next.controllerVersion(), next.mode(), next.captureState());
        } else if (lossLogged) {
            LOG.infof("Regained contact with the controller for %s: desired state version %d, controller version %s, mode %s, capture state %s",
                    identity(), next.version(), next.controllerVersion(), next.mode(), next.captureState());
        }
        lossLogged = false;
        // the applied state is acknowledged only by the next poll, which the controller's shutdown delays instead of retrying at once
        return shuttingDown.asBoolean() ? delayed(shutdownPollDelay()) : this::begin;
    }

    private ProxySnapshot snapshotOf(JsonNode body, long receivedAt) {
        JsonNode versionNode = body.path("version");
        if (!versionNode.isIntegralNumber() || !versionNode.canConvertToLong() || versionNode.asLong() < 0 || !body.path("controllerVersion").isTextual()) {
            return null;
        }
        long version = versionNode.asLong();
        String controllerVersion = body.get("controllerVersion").asText();
        ProxySnapshot previous = admission.snapshot();
        Mode mode = parseEnum(Mode.class, body.path("mode"));
        if (!controllerVersion.equals(ownVersion)) {
            if (mode == null) {
                mode = previous == null ? Mode.BLUE : previous.mode();
            }
            return new ProxySnapshot(version, controllerVersion, mode, false, CaptureState.SLEEPING, false, null, null, true, null);
        }
        JsonNode captureNode = body.path("captureState");
        boolean captureUnknown = captureNode.isMissingNode() || captureNode.isNull();
        CaptureState capture = captureUnknown ? null : parseEnum(CaptureState.class, captureNode);
        if (mode == null || (!captureUnknown && capture == null) || !body.path("closing").isBoolean() || !body.path("frozen").isBoolean()) {
            return null;
        }
        JsonNode drain = body.path("remainingDrainMs");
        Long deadline = null;
        if (drain.isIntegralNumber()) {
            if (drain.bigIntegerValue().signum() < 0) {
                return null;
            }
            long millis = drain.canConvertToLong() ? Math.min(drain.asLong(), MAX_DRAIN_MILLIS) : MAX_DRAIN_MILLIS;
            deadline = receivedAt + millis * 1_000_000;
        } else if (!drain.isMissingNode() && !drain.isNull()) {
            return null;
        }
        JsonNode hash = body.path("rulesHash");
        JsonNode rules = body.path("rules");
        JsonNode revision = body.path("rulesRevision");
        if ((!hash.isMissingNode() && !hash.isNull() && !hash.isTextual())
                || (!rules.isMissingNode() && !rules.isNull() && !rules.isTextual())
                || (!revision.isMissingNode() && (!revision.isIntegralNumber() || !revision.canConvertToLong() || revision.asLong() < 0))) {
            return null;
        }
        return new ProxySnapshot(version, controllerVersion, mode, body.get("closing").asBoolean(), capture, body.get("frozen").asBoolean(),
                text(hash), text(rules), false, deadline, null, revision.isMissingNode() ? 0 : revision.asLong());
    }

    private static String text(JsonNode node) {
        return node.isTextual() ? node.asText() : null;
    }

    private static <E extends Enum<E>> E parseEnum(Class<E> type, JsonNode node) {
        if (!node.isTextual()) {
            return null;
        }
        try {
            return Enum.valueOf(type, node.asText());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Outcome outcome(String name) {
        try {
            return Outcome.valueOf(name);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static JsonNode parse(String body) {
        try {
            JsonNode node = body == null ? null : MAPPER.readTree(body);
            return node != null && node.isObject() ? node : null;
        } catch (JsonProcessingException e) {
            return null;
        }
    }
}
