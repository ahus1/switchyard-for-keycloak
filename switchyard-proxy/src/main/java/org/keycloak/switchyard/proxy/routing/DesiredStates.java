// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;

import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.freeze.RulesDistribution;
import org.keycloak.switchyard.proxy.state.CaptureBarrier;
import org.keycloak.switchyard.proxy.state.ControllerState;
import org.keycloak.switchyard.proxy.state.DesiredState;
import org.keycloak.switchyard.proxy.state.ProxyMembership;
import org.keycloak.switchyard.proxy.state.StateStore;

/**
 * The controller's desired state as a proxy polls it (feature 027, R-PRX-117, R-PRX-136).
 * The persisted desired-state version advances with the return barrier, a capture change that freezes or releases, a rules reload and the closing step;
 * this service advances it also when the mode, the capture state, the freeze, the drain's deadline or the rules change by another path, so that
 * every change a proxy must apply has a version of its own.
 * The closing step is not a change here: it follows from the deadline, and {@link CutoverCoordination#beginClosing} publishes its version.
 */
public final class DesiredStates {

    private record Fingerprint(Mode mode, CaptureState capture, boolean decided, boolean frozen, Instant deadline, long rulesRevision) {
    }

    private final StateStore store;
    private final ProxyMembership membership;
    private final RulesDistribution rules;
    private final String controllerVersion;
    private final Clock clock;
    private Fingerprint published;

    public DesiredStates(StateStore store, ProxyMembership membership, RulesDistribution rules, String controllerVersion, Clock clock) {
        this.store = Objects.requireNonNull(store);
        this.membership = Objects.requireNonNull(membership);
        this.rules = Objects.requireNonNull(rules);
        this.controllerVersion = Objects.requireNonNull(controllerVersion);
        this.clock = Objects.requireNonNull(clock);
    }

    /** The version a proxy acknowledges for the state now; it advances first if a change has no version yet. */
    public long version() {
        return current().version();
    }

    /** The desired state now, with a freshly calculated remaining drain time. */
    public DesiredState current() {
        publishChange();
        return rules.desired(this::build);
    }

    /** Publishes a new version when the mode, capture state, freeze, drain deadline or rules changed since the last one; the controller calls it regularly. */
    public synchronized void publishChange() {
        Fingerprint now = fingerprint(store.current());
        if (now.equals(published)) {
            return;
        }
        membership.serialized(() -> {
            while (true) {
                StateStore.State state = store.current();
                ControllerState before = state.controller();
                Fingerprint seen = fingerprint(state);
                if (store.compareAndSetController(before, before.published(Math.addExact(before.desiredVersion(), 1), before.returnBarrier()))) {
                    published = seen;
                    return null;
                }
            }
        });
    }

    private Fingerprint fingerprint(StateStore.State state) {
        return new Fingerprint(state.mode(), state.capture(), state.captureDecided(), CaptureBarrier.frozen(state), state.drainDeadline(), rules.rulesRevision());
    }

    private DesiredState build(StateStore.State state) {
        Instant now = clock.instant();
        boolean closing = state.closing(now);
        Long remaining = null;
        if (state.mode().draining() && state.drainDeadline() != null) {
            remaining = closing ? 0 : Math.max(0, state.drainDeadline().toEpochMilli() - now.toEpochMilli());
        }
        return new DesiredState(state.controller().desiredVersion(), controllerVersion, state.mode(), closing,
                state.captureDecided() ? state.capture() : null, CaptureBarrier.frozen(state), remaining, null, null);
    }
}
