// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import java.util.Objects;
import java.util.Optional;

import org.keycloak.switchyard.common.CaptureState;

/**
 * The orchestration of an operator's capture change on the controller (feature 027, R-CAP-7, R-CAP-10, R-CAP-23, R-CAP-24): the existing checks, then the
 * {@link CaptureBarrier}, both under the controller's state-change boundary, so a check cannot be forgotten and a start, cancellation and the first push are ordered.
 * It is not wired into {@code ManagementRoutes} until T-339 activates the controller role; the monolith keeps its own handler until then.
 * It returns before any push completes; the caller waits on {@link CaptureBarrier.Result#push()} outside the boundary.
 *
 * @param <R> what a refusing check returns, for the caller to turn into its response
 */
public final class CaptureChange<R> {

    /** The checks that refuse a capture change, for example a drain in progress or a preflight error that blocks recording. */
    @FunctionalInterface
    public interface Checks<R> {
        Optional<R> refuse(CaptureState current, CaptureState next);
    }

    /** {@code refusal} is set when a check refused, and then nothing changed; otherwise {@code result} is the barrier's decision. */
    public record Outcome<R>(R refusal, CaptureBarrier.Result result, CaptureState previous) {

        public boolean refused() {
            return refusal != null;
        }
    }

    private final Object stateChange;
    private final StateStore store;
    private final CaptureBarrier barrier;
    private final Checks<R> checks;
    private final Runnable onSleeping;

    /**
     * @param stateChange the controller's state-change boundary, which this class takes for every call
     * @param onSleeping  runs when a change to {@code SLEEPING} is accepted, for example clearing lost spill files
     */
    public CaptureChange(Object stateChange, StateStore store, CaptureBarrier barrier, Checks<R> checks, Runnable onSleeping) {
        this.stateChange = Objects.requireNonNull(stateChange);
        this.store = Objects.requireNonNull(store);
        this.barrier = Objects.requireNonNull(barrier);
        this.checks = Objects.requireNonNull(checks);
        this.onSleeping = Objects.requireNonNull(onSleeping);
    }

    /**
     * Applies an operator's request.
     *
     * @throws StateStore.StateWriteException if the change could not be persisted; the previous state then remains (R-PRX-32)
     */
    public Outcome<R> change(CaptureState next, String caller) {
        Objects.requireNonNull(next);
        synchronized (stateChange) {
            CaptureState previous = store.current().capture();
            Optional<R> refusal = checks.refuse(previous, next);
            if (refusal.isPresent()) {
                return new Outcome<>(refusal.get(), null, previous);
            }
            CaptureBarrier.Result result = next == CaptureState.RECORDING ? barrier.requestStart(caller) : barrier.requestStop(caller);
            if (next == CaptureState.SLEEPING) {
                onSleeping.run();
            }
            return new Outcome<>(null, result, previous);
        }
    }

    /**
     * Cancels a pending start that a check now refuses, otherwise continues the pending operation; call it on each report and regularly, and after a restart.
     * A start that has begun recording is never cancelled.
     */
    public Outcome<R> resume() {
        synchronized (stateChange) {
            StateStore.State state = store.current();
            ControllerState.PendingCapture pending = state.controller().pendingCapture();
            if (pending != null && pending.target() == CaptureState.RECORDING && state.capture() != CaptureState.RECORDING) {
                Optional<R> refusal = checks.refuse(state.capture(), CaptureState.RECORDING);
                if (refusal.isPresent()) {
                    return new Outcome<>(refusal.get(), barrier.cancel(), state.capture());
                }
            }
            return new Outcome<>(null, barrier.evaluate(), state.capture());
        }
    }
}
