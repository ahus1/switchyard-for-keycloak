// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServerRequest;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DecisionAnswer;
import org.keycloak.switchyard.common.RoutingDecision;

/**
 * The extension's decision route for stub clusters, with the rules of its {@code StateStore}: a lower generation is stale, the same generation with other
 * content conflicts, a fenced generation is stale, and a conditional sleep stores only while the cluster records the epoch it ends (R-PRX-157, R-CAP-32,
 * R-PRX-163).
 * A copy keeps a standby's capture state unless it is a sleep.
 */
public final class FakeDecisions {

    public static final String PATH = "/realms/master/switchyard/decision";
    public static final String EPOCH = "epoch-1";
    /** The clone-ready marker that a recording record carries, so that both clusters prove they belong to the epoch (R-CAP-27). */
    public static final String MARKER = "marker-1";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private volatile RoutingDecision stored;
    private long fenced;
    /** Each generation fenced, in order. */
    public final List<Long> fences = new CopyOnWriteArrayList<>();
    /** Each decision posted, in order, with its site. */
    public final List<String> sites = new CopyOnWriteArrayList<>();
    public final List<RoutingDecision> posts = new CopyOnWriteArrayList<>();
    /** Answers a commit with 503, an unknown outcome, while it is false. */
    public volatile java.util.function.BooleanSupplier accepts = () -> true;
    private final Consumer<RoutingDecision> onStored;

    /** @param onStored runs when a decision is stored, for the stub's capture report */
    public FakeDecisions(Consumer<RoutingDecision> onStored) {
        this.onStored = Objects.requireNonNull(onStored);
    }

    /** A stored decision of generation 1 toward {@code destination} on the proxy route, recording in {@link #EPOCH} or sleeping. */
    public static RoutingDecision seed(ClusterName destination, CaptureState state) {
        return new RoutingDecision(1, destination, state, CaptureRoute.PROXY, state == CaptureState.RECORDING ? EPOCH : null, null, null, null);
    }

    public FakeDecisions store(RoutingDecision decision) {
        stored = decision;
        return this;
    }

    public RoutingDecision stored() {
        return stored;
    }

    /** Answers a request to the decision route and returns true, or returns false for any other path. */
    public boolean handle(HttpServerRequest request, Buffer body) {
        boolean fence = request.path().equals(PATH + "/fence");
        if (!request.path().equals(PATH) && !fence) {
            return false;
        }
        try {
            if (fence) {
                long generation = Long.parseLong(request.getParam("generation"));
                fences.add(generation);
                synchronized (this) {
                    fenced = Math.max(fenced, generation);
                }
            }
            if (fence || request.method().name().equals("GET")) {
                RoutingDecision current = stored;
                if (current == null) {
                    request.response().setStatusCode(404).putHeader("Content-Type", "application/json").end("{\"error\":\"no_decision\"}");
                } else {
                    request.response().putHeader("Content-Type", "application/json").end(MAPPER.writeValueAsString(record(current)));
                }
                return true;
            }
            RoutingDecision decision = MAPPER.readValue(body.getBytes(), RoutingDecision.class);
            String site = request.getParam("site");
            sites.add(site);
            posts.add(decision);
            if (!accepts.getAsBoolean()) {
                request.response().setStatusCode(503).end();
                return true;
            }
            DecisionAnswer answer = commit(decision, "copy".equals(site));
            request.response().setStatusCode(answer.outcome().stored() ? 200 : 409).putHeader("Content-Type", "application/json")
                    .end(MAPPER.writeValueAsString(answer));
        } catch (Exception e) {
            request.response().setStatusCode(400).end();
        }
        return true;
    }

    private synchronized DecisionAnswer commit(RoutingDecision decision, boolean copy) {
        RoutingDecision current = stored;
        if (decision.generation() <= fenced) {
            return answer(DecisionAnswer.Outcome.STALE, current);
        }
        if (decision.endedEpoch() != null) {
            boolean records = current != null && current.captureState() == CaptureState.RECORDING && decision.endedEpoch().equals(current.recordingEpoch());
            if (!records || decision.generation() < current.generation()) {
                return answer(DecisionAnswer.Outcome.STALE, current);
            }
            return keep(new RoutingDecision(decision.generation(), decision.destination(), CaptureState.SLEEPING, decision.route(), null, null, null, null));
        }
        if (current != null && decision.generation() < current.generation()) {
            return answer(DecisionAnswer.Outcome.STALE, current);
        }
        RoutingDecision next = copy && current != null && decision.captureState() != CaptureState.SLEEPING
                ? new RoutingDecision(decision.generation(), decision.destination(), current.captureState(), decision.route(),
                        current.captureState() == CaptureState.RECORDING ? current.recordingEpoch() : null, decision.drainPhase(), decision.drainFrom(),
                        decision.drainDeadline())
                : decision;
        if (current != null && decision.generation() == current.generation()) {
            return answer(current.equals(next) ? DecisionAnswer.Outcome.IDENTICAL : DecisionAnswer.Outcome.CONFLICT, current);
        }
        return keep(next);
    }

    private DecisionAnswer keep(RoutingDecision next) {
        stored = next;
        onStored.accept(next);
        return answer(DecisionAnswer.Outcome.COMMITTED, next);
    }

    private static DecisionAnswer answer(DecisionAnswer.Outcome outcome, RoutingDecision current) {
        return new DecisionAnswer(outcome, current == null ? null : record(current));
    }

    /**
     * The record of a stored decision; a recording one carries {@link #MARKER} and names the epoch's active source, which the controller clones from.
     * The seeded epoch {@link #EPOCH} starts on BLUE; any other epoch on the decision's destination.
     */
    public static CaptureRecord record(RoutingDecision d) {
        boolean recording = d.captureState() == CaptureState.RECORDING && d.recordingEpoch() != null;
        ClusterName source = !recording ? null : EPOCH.equals(d.recordingEpoch()) ? ClusterName.BLUE : d.destination();
        return new CaptureRecord(d.captureState(), 1L, d.route(), d.generation(), d.destination(), d.recordingEpoch(), recording ? MARKER : null, recording ? Boolean.TRUE : null,
                source, d.drainPhase(), d.drainFrom(), d.drainDeadline());
    }
}
