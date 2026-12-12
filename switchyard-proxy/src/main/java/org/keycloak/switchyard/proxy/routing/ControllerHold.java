// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.context.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.ReadStream;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.BearerAuth;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.state.ControllerClient;
import org.keycloak.switchyard.proxy.state.StateStore;

/**
 * The controller's hold: it waits, event-driven, until no batch queued for a target names any of the keys, or the hold timeout passes (R-PRX-19, R-PRX-132, D-47).
 * A proxy asks over {@link #handle} and holds the request meanwhile; {@link RequestHold} also uses it in-process while one process runs both roles.
 * The limit of held requests per target is the proxy's alone: every proxy takes a slot before it calls and its waiters free it on release, timeout or disconnect,
 * so the controller has no cap that one proxy's holds could use up for another; a call is bounded by the proxy's hold timeout and its connection (D-314).
 * Once the drain has ended, a call answers {@code NONE} at once, without a hold (R-PRX-140).
 * Neither keys nor the secret are logged.
 */
@ApplicationScoped
public class ControllerHold {

    /**
     * What a hold ended with: {@code NONE} when no queued batch names a key, {@code CANCELLED} when the caller went away,
     * and, at the proxy only, {@code OVERFLOW} at its limit and {@code REFUSED} when the controller refused the call as too large or malformed.
     */
    public enum Outcome {
        NONE, OVERFLOW, REFUSED, RELEASED, TIMEOUT, CANCELLED
    }

    /** The result of {@link #start}: either {@link #immediate()} or, for a held request, {@link #done()}. */
    public record Wait(Outcome immediate, Future<Outcome> done) {
    }

    /** The most bytes of a hold call that the controller reads, whatever the listener or the configuration allows (R-PRX-132). */
    public static final int MAX_BODY_BYTES = 1_048_576;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Inject
    Vertx vertx;

    @Inject
    SwitchyardConfig config;

    @Inject
    SwitchyardEventStore store;

    @Inject
    BearerAuth auth;

    @Inject
    StateStore modes;

    private final Map<ClusterName, AtomicInteger> current = new EnumMap<>(ClusterName.class);
    private final Set<Hold> holding = ConcurrentHashMap.newKeySet();
    /**
     * Counts the ends of a drain; a hold carries the count it saw before it checked the drain.
     * A release ends the holds of the count it ends, which includes one that registers late, and never one of the next drain (R-PRX-140).
     */
    private final AtomicLong returns = new AtomicLong();
    /** Runs between a call's check of the drain and its registration; a test pauses the call here. */
    volatile Runnable afterDrainCheck = () -> {
    };
    /** Runs after a hold registered and before it installs its timer and waiter; a test ends the drain here. */
    volatile Runnable afterRegister = () -> {
    };
    /** Runs after a release counted the end of a drain and before it visits the holds; a test starts a hold of the next drain here. */
    volatile Runnable duringRelease = () -> {
    };

    public ControllerHold() {
        for (ClusterName name : ClusterName.values()) {
            current.put(name, new AtomicInteger());
        }
    }

    int current(ClusterName target) {
        return current.get(target).get();
    }

    /** The ingest span contexts of the batches a hold for these keys could wait for (R-TRC-8). */
    List<Context> blockingContexts(ClusterName target, Set<String> keys, int max) {
        return store.blockingContexts(target, keys, max);
    }

    /**
     * Starts a hold that is released on {@code context}, which also runs its waiters' actions; completing {@code gone} cancels it and frees its slot (R-PRX-98).
     * With a {@code limit} of waiters per target, a request that would block beyond it is {@code OVERFLOW} and does not wait: this is the one process's own limit.
     * The wait never fails.
     */
    Wait start(ClusterName target, Set<String> keys, io.vertx.core.Context context, Future<Void> gone, int limit) {
        return start(target, keys, context, gone, limit, returns.get());
    }

    private Wait start(ClusterName target, Set<String> keys, io.vertx.core.Context context, Future<Void> gone, int limit, long seenReturns) {
        Optional<CompletionStage<Void>> blocking = keys.isEmpty() ? Optional.empty() : store.blocking(target, keys);
        if (blocking.isEmpty()) {
            return new Wait(Outcome.NONE, null);
        }
        AtomicInteger c = current.get(target);
        if (c.incrementAndGet() > limit) {
            c.decrementAndGet();
            return new Wait(Outcome.OVERFLOW, null);
        }
        Hold hold = new Hold(target, keys, c, context, seenReturns);
        holding.add(hold);
        afterRegister.run();
        hold.begin(blocking.get());
        gone.onSuccess(v -> hold.cancel());
        if (returns.get() > seenReturns) {
            hold.release();
        }
        return new Wait(null, hold.done.future());
    }

    /**
     * Releases every held request now, without waiting for its batches or its timeout, as the drain's protection ends with a return (R-PRX-140).
     * It ends only the holds of the drain that ended: one that began under an earlier count, wherever it is in its start, and not one of a drain that began since.
     * A hold ends once, so one that already ended or ends meanwhile is unaffected; the release waits for nothing.
     */
    public void releaseAll() {
        long ended = returns.getAndIncrement();
        duringRelease.run();
        for (Hold hold : holding) {
            if (hold.epoch <= ended) {
                hold.release();
            }
        }
    }

    /**
     * Answers an authenticated hold call, {@code {"target":…,"keys":[…]}}: {@code 401} without the secret, {@code 413} for a body beyond {@link #MAX_BODY_BYTES},
     * {@code 400} for a malformed one, and otherwise {@code 200} with the outcome once the hold ends; completing {@code gone}, as the proxy's connection closed, ends it (R-PRX-132).
     */
    public Future<ControllerClient.Reply> handle(String authorization, String body, Future<Void> gone) {
        if (!auth.matches(authorization)) {
            return Future.succeededFuture(new ControllerClient.Reply(401, ""));
        }
        if (body == null || body.length() > MAX_BODY_BYTES || body.getBytes(StandardCharsets.UTF_8).length > MAX_BODY_BYTES) {
            return Future.succeededFuture(new ControllerClient.Reply(body == null ? 400 : 413, ""));
        }
        return answer(body, gone);
    }

    /**
     * As {@link #handle(String, String, Future)} for a body that is still arriving: it authenticates before it reads anything, keeps at most {@link #MAX_BODY_BYTES} of it,
     * and on passing the limit pauses the stream, drops what it has and answers {@code 413}, so a body of any length costs no more than the limit.
     */
    public Future<ControllerClient.Reply> handle(String authorization, ReadStream<Buffer> stream, Future<Void> gone) {
        if (!auth.matches(authorization)) {
            stream.pause();
            return Future.succeededFuture(new ControllerClient.Reply(401, ""));
        }
        Promise<ControllerClient.Reply> reply = Promise.promise();
        Buffer body = Buffer.buffer();
        stream.handler(chunk -> {
            if (reply.future().isComplete()) {
                return;
            }
            if (body.length() + chunk.length() > MAX_BODY_BYTES) {
                stream.handler(null);
                stream.pause();
                reply.complete(new ControllerClient.Reply(413, ""));
                return;
            }
            body.appendBuffer(chunk);
        });
        stream.exceptionHandler(e -> reply.tryComplete(new ControllerClient.Reply(400, "")));
        stream.endHandler(v -> {
            if (!reply.future().isComplete()) {
                answer(body.toString(StandardCharsets.UTF_8), gone).onSuccess(reply::tryComplete);
            }
        });
        stream.resume();
        return reply.future();
    }

    private Future<ControllerClient.Reply> answer(String body, Future<Void> gone) {
        // a return or a finished cutover ends the drain's protection at once, also for a call that a proxy sent under the old mode
        long seenReturns = returns.get();
        if (!modes.current().mode().draining()) {
            return Future.succeededFuture(answer(Outcome.NONE));
        }
        ClusterName target;
        Set<String> keys = new HashSet<>();
        try {
            JsonNode node = MAPPER.readTree(body);
            target = ClusterName.valueOf(node.path("target").asText());
            JsonNode names = node.path("keys");
            if (!names.isArray()) {
                return Future.succeededFuture(new ControllerClient.Reply(400, ""));
            }
            for (JsonNode key : names) {
                if (!key.isTextual()) {
                    return Future.succeededFuture(new ControllerClient.Reply(400, ""));
                }
                keys.add(key.asText());
            }
        } catch (Exception e) {
            return Future.succeededFuture(new ControllerClient.Reply(400, ""));
        }
        afterDrainCheck.run();
        Wait started = start(target, keys, vertx.getOrCreateContext(), gone, Integer.MAX_VALUE, seenReturns);
        Future<Outcome> outcome = started.immediate() != null ? Future.succeededFuture(started.immediate()) : started.done();
        return outcome.map(o -> answer(o == Outcome.CANCELLED ? Outcome.RELEASED : o));
    }

    private static ControllerClient.Reply answer(Outcome outcome) {
        return new ControllerClient.Reply(200, "{\"outcome\":\"" + outcome.name() + "\"}");
    }

    /**
     * The registration on a batch's stage; a cancelled waiter is skipped when the stage completes, and is not removed from it (R-PRX-98).
     * Cancelling drops the action, so the registration no longer keeps the hold and its context alive.
     */
    private static final class Waiter {
        private volatile Runnable action;

        void fire() {
            Runnable a = action;
            if (a != null) {
                a.run();
            }
        }

        void cancel() {
            action = null;
        }
    }

    /**
     * One held request: it waits for the end of the latest batch that names its keys and asks again at each end, until none is left or the timeout passes (R-PRX-91).
     * Its state is touched only on the request's context.
     */
    private final class Hold {
        private final ClusterName target;
        private final Set<String> keys;
        private final AtomicInteger current;
        private final io.vertx.core.Context context;
        final long epoch;
        final Promise<Outcome> done = Promise.promise();
        private long timer;
        private boolean finished;
        private Waiter waiter;

        Hold(ClusterName target, Set<String> keys, AtomicInteger current, io.vertx.core.Context context, long epoch) {
            this.target = target;
            this.keys = keys;
            this.current = current;
            this.context = context;
            this.epoch = epoch;
        }

        /** Installs the timer and the waiter unless the hold ended already; it and {@link #end} exclude each other, so nothing is installed after the end. */
        synchronized void begin(CompletionStage<Void> stage) {
            if (finished) {
                return;
            }
            timer = vertx.setTimer(Math.max(1, config.hold().timeout().toMillis()), id -> finish(true, false));
            waitFor(stage);
        }

        private synchronized void waitFor(CompletionStage<Void> stage) {
            if (finished) {
                return;
            }
            Waiter next = new Waiter();
            waiter = next;
            next.action = () -> context.runOnContext(x -> next());
            stage.whenComplete((v, e) -> next.fire());
        }

        private void next() {
            if (isFinished()) {
                return;
            }
            Optional<CompletionStage<Void>> blocking = store.blocking(target, keys);
            if (blocking.isPresent()) {
                waitFor(blocking.get());
            } else {
                finish(false, false);
            }
        }

        private synchronized boolean isFinished() {
            return finished;
        }

        void cancel() {
            context.runOnContext(x -> finish(false, true));
        }

        /** Ends the hold now and answers on its context, for a release from any thread. */
        void release() {
            Outcome outcome = end(false, false);
            if (outcome != null) {
                context.runOnContext(x -> done.complete(outcome));
            }
        }

        void finish(boolean expired, boolean cancelled) {
            Outcome outcome = end(expired, cancelled);
            if (outcome != null) {
                done.complete(outcome);
            }
        }

        /** The one transition to finished, which frees the slot, the timer and the waiter; {@code null} when the hold had ended already. */
        private synchronized Outcome end(boolean expired, boolean cancelled) {
            if (finished) {
                return null;
            }
            finished = true;
            holding.remove(this);
            if (waiter != null) {
                waiter.cancel();
            }
            boolean timedOut = expired && store.blocking(target, keys).isPresent();
            vertx.cancelTimer(timer);
            current.decrementAndGet();
            return cancelled ? Outcome.CANCELLED : timedOut ? Outcome.TIMEOUT : Outcome.RELEASED;
        }
    }
}
