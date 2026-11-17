// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import org.keycloak.switchyard.common.CaptureState;

import java.time.Clock;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/** A {@link StateStore} that keeps its state only in memory, for the {@code dev} and {@code test} profiles (R-PRX-35). */
public final class InMemoryStateStore implements StateStore {

    private final AtomicReference<State> state;
    private final Clock clock;

    public InMemoryStateStore(Mode initial, Clock clock) {
        this.state = new AtomicReference<>(new State(Objects.requireNonNull(initial), null, null, null));
        this.clock = clock;
    }

    @Override
    public State current() {
        return state.get();
    }

    @Override
    public synchronized boolean compareAndSet(Mode expected, Mode next, String source) {
        State before = state.get();
        if (before.mode() != Objects.requireNonNull(expected)) {
            return false;
        }
        state.set(new State(Objects.requireNonNull(next), before.capture(), clock.instant(), source));
        return true;
    }

    @Override
    public synchronized void setCapture(CaptureState next, String source) {
        State before = state.get();
        state.set(new State(before.mode(), Objects.requireNonNull(next), clock.instant(), source));
    }

    @Override
    public synchronized boolean adoptCapture(CaptureState next, String source) {
        if (state.get().capture() != null) {
            return false;
        }
        setCapture(next, source);
        return true;
    }
}
