// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.routing.ControllerHold.Outcome;
import org.keycloak.switchyard.proxy.state.ControllerClient;
import org.keycloak.switchyard.proxy.state.ControllerProtocol;

/**
 * The proxy's side of the hold call (R-PRX-132, R-PRX-135): an asynchronous, authenticated call to the controller through the same transport as its poll.
 * A failure to connect, no complete reply in time, an invalid reply and any status but {@code 200}, {@code 400} and {@code 413} fail the call and establish the bypass
 * on the {@link ControllerClient}; a hold that ends in {@code TIMEOUT} is a reply, and a call that the controller refuses as malformed or too large ({@code 400}, {@code 413})
 * ends in {@code REFUSED}, which says nothing of the controller's reachability (D-316).
 * The call is UTF-8 JSON, which the proxy keeps within {@link #MAX_CALL_BYTES}, the bound the controller reads; keys are never truncated, and a key over {@link #MAX_KEY_BYTES} is omitted.
 * Cancelling a call, as its request's connection closed or its hold timeout passed, is no failure.
 * Neither the keys nor the secret appear in an error.
 * Nothing creates it yet; the activation comes in T-339.
 */
public final class ControllerHoldCaller {

    /** One call in progress; {@link #result()} fails when the controller could not be reached. */
    public interface Call {
        CompletionStage<Outcome> result();

        void cancel();
    }

    /** The most bytes of one key in UTF-8 that a call carries (R-PRX-132). */
    public static final int MAX_KEY_BYTES = 4096;

    /** The most bytes of a serialized call in UTF-8, which is what the controller reads at most (R-PRX-132). */
    public static final int MAX_CALL_BYTES = ControllerHold.MAX_BODY_BYTES;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ControllerClient.Transport transport;
    private final ControllerClient client;
    private final Duration connectTimeout;
    private final Duration responseTimeout;

    /** @param responseTimeout the longest wait for a reply, a little above the hold timeout, which the caller enforces itself */
    public ControllerHoldCaller(ControllerClient.Transport transport, ControllerClient client, Duration connectTimeout, Duration responseTimeout) {
        this.transport = transport;
        this.client = client;
        this.connectTimeout = connectTimeout;
        this.responseTimeout = responseTimeout;
    }

    /** Whether the controller is established as unreachable and requests are forwarded without a hold (R-PRX-135). */
    public boolean bypassed() {
        return client.holdBypassed();
    }

    /** The call for the target and keys, sorted, as UTF-8 JSON. */
    static String serialize(ClusterName target, Set<String> keys) {
        ObjectNode body = MAPPER.createObjectNode().put("target", target.name());
        ArrayNode names = body.putArray("keys");
        new TreeSet<>(keys).forEach(names::add);
        return body.toString();
    }

    /**
     * Asks whether a batch queued for the target names any of the keys and waits for it, with a {@link #serialize serialized} call of at most {@link #MAX_CALL_BYTES}.
     * The {@code headers} carry the hold span's trace context.
     */
    public Call call(String body, Map<String, String> headers) {
        CompletableFuture<Outcome> result = new CompletableFuture<>();
        long observed = client.recoveries();
        AtomicBoolean cancelled = new AtomicBoolean();
        ControllerClient.Operation operation;
        try {
            operation = transport.post(ControllerProtocol.HOLD_PATH, body, headers, connectTimeout, responseTimeout);
        } catch (Exception e) {
            client.controllerUnreachable(observed);
            result.completeExceptionally(new IllegalStateException("the hold call failed"));
            return new Done(result);
        }
        operation.result().whenComplete((reply, error) -> {
            if (cancelled.get() || error instanceof CancellationException) {
                result.completeExceptionally(new CancellationException("cancelled"));
                return;
            }
            Outcome outcome = null;
            if (error == null && reply != null) {
                outcome = reply.status() == 400 || reply.status() == 413 ? Outcome.REFUSED : reply.status() == 200 ? parse(reply.body()) : null;
            }
            if (outcome == null) {
                client.controllerUnreachable(observed);
                result.completeExceptionally(new IllegalStateException("the hold call failed"));
            } else {
                result.complete(outcome);
            }
        });
        return new Call() {
            @Override
            public CompletionStage<Outcome> result() {
                return result;
            }

            @Override
            public void cancel() {
                cancelled.set(true);
                operation.cancel();
            }
        };
    }

    private static Outcome parse(String body) {
        try {
            JsonNode node = MAPPER.readTree(body);
            Outcome outcome = Outcome.valueOf(node.path("outcome").asText());
            return switch (outcome) {
                case NONE, RELEASED, TIMEOUT -> outcome;
                default -> null;
            };
        } catch (Exception e) {
            return null;
        }
    }

    private record Done(CompletableFuture<Outcome> future) implements Call {
        @Override
        public CompletionStage<Outcome> result() {
            return future;
        }

        @Override
        public void cancel() {
        }
    }
}
