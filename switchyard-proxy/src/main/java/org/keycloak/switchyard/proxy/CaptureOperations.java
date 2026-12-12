// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

import io.vertx.core.Vertx;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.routing.CutoverRun;
import org.keycloak.switchyard.proxy.state.CaptureBarrier;
import org.keycloak.switchyard.proxy.state.CaptureChange;
import org.keycloak.switchyard.proxy.state.StateStore;

/**
 * The controller's capture changes: the checks of an operator's request and the {@link CaptureBarrier}, under the state-change boundary (R-CAP-7, R-CAP-10, R-CAP-23, R-CAP-24).
 * A timer and each proxy's report call {@link #resume()}, so a pending start or stop moves on without a new request.
 */
@ApplicationScoped
public class CaptureOperations {

    private static final Logger LOG = Logger.getLogger(CaptureOperations.class);
    private static final long RESUME_MILLIS = 500;

    /** What a check refuses with, for the response of the request that asked. */
    public record Refused(StatusCode code, String reason, String next) {
    }

    @Inject
    CutoverRun cutoverRun;

    @Inject
    StateStore modes;

    @Inject
    CaptureBarrier barrier;

    @Inject
    Preflight preflight;

    @Inject
    SwitchyardEventStore store;

    @Inject
    Vertx vertx;

    private volatile CaptureChange<Refused> change;

    private CaptureChange<Refused> change() {
        CaptureChange<Refused> current = change;
        if (current == null) {
            synchronized (this) {
                if (change == null) {
                    change = new CaptureChange<>(cutoverRun.stateChange(), modes, barrier, this::refuse, () -> {
                        for (ClusterName cluster : ClusterName.values()) {
                            store.clearLostSpill(cluster);
                        }
                    });
                }
                current = change;
            }
        }
        return current;
    }

    /** Resumes a pending operation after a restart and then regularly; the controller role starts it. */
    public void start() {
        vertx.setPeriodic(RESUME_MILLIS, id -> {
            if (modes.current().controller().pendingCapture() != null) {
                vertx.executeBlocking(() -> {
                    resume();
                    return null;
                }, false).onFailure(e -> LOG.debugf("Resuming the capture operation failed: %s", e.toString()));
            }
        });
        vertx.executeBlocking(() -> {
            resume();
            return null;
        }, false);
    }

    public CaptureChange.Outcome<Refused> change(CaptureState next, String caller) {
        return change().change(next, caller);
    }

    /** Continues the pending operation, or cancels a pending start that a check now refuses. */
    public CaptureChange.Outcome<Refused> resume() {
        return change().resume();
    }

    private Optional<Refused> refuse(CaptureState current, CaptureState next) {
        var mode = modes.current().mode();
        if (mode.draining()) {
            return Optional.of(new Refused(StatusCode.CAPTURE_CHANGE_WHILE_DRAINING, "the capture state cannot be changed while the mode is " + mode,
                    "wait until draining ends, then request again"));
        }
        return next == CaptureState.RECORDING ? blocking(preflight.run()) : Optional.empty();
    }

    /** The refusal of a wake or the start of a cutover while an extension runs another Switchyard version than the proxy (R-STA-10) or a node's clock differs from the proxy's (R-PRE-17). */
    static Optional<Refused> blocking(Preflight.Result result) {
        for (StatusCode code : List.of(StatusCode.VERSION_MISMATCH, StatusCode.CLOCK_DIFFERS)) {
            var errors = result.errors(code);
            if (!errors.isEmpty()) {
                return Optional.of(new Refused(code, errors.stream().map(Preflight.Check::detail).collect(Collectors.joining("; ")), errors.get(0).next()));
            }
        }
        return Optional.empty();
    }
}
