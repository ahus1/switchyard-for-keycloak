// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;

import java.time.Clock;
import java.util.Map;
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
    public synchronized boolean compareAndSet(Mode expected, Mode next, String source, String by, Map<ClusterName, Timeline.Counters> counters) {
        State before = state.get();
        if (before.mode() != Objects.requireNonNull(expected)) {
            return false;
        }
        state.set(before.withMode(Objects.requireNonNull(next), clock.instant(), source, by, counters));
        return true;
    }

    @Override
    public synchronized void setCapture(CaptureState next, String source, String by) {
        state.set(state.get().withCapture(Objects.requireNonNull(next), clock.instant(), source, by));
    }

    @Override
    public synchronized void clearTimeline(String by) {
        state.set(state.get().cleared(clock.instant(), by));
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
