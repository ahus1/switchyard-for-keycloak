// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.freeze;

import java.util.Objects;
import java.util.function.Function;

import org.keycloak.switchyard.proxy.state.ControllerState;
import org.keycloak.switchyard.proxy.state.DesiredState;
import org.keycloak.switchyard.proxy.state.StateStore;

/**
 * Publishes the controller's validated rules with the shared desired-state version.
 * The split-role wiring creates this service in T-339.
 */
public final class RulesDistribution {

    private final RulesFile file;
    private final StateStore store;
    private long rulesRevision;

    public RulesDistribution(RulesFile file, StateStore store) {
        this.file = Objects.requireNonNull(file);
        this.store = Objects.requireNonNull(store);
        synchronized (file) {
            rulesRevision = advanceVersion();
        }
    }

    /** A valid reload advances the persisted desired-state version before publishing the new rules. */
    public RulesFile.Reload reload() {
        synchronized (file) {
            RulesFile.Prepared prepared = file.prepareReload();
            long revision = advanceVersion();
            file.publish(prepared);
            rulesRevision = revision;
            return prepared.reload();
        }
    }

    /** The desired-state version at the last controller start or valid reload; every proxy must apply at least this version for the rules to be in force. */
    public long rulesRevision() {
        synchronized (file) {
            return rulesRevision;
        }
    }

    /** Reads the version and rules together; the caller builds the other fields from that state. */
    public DesiredState desired(Function<StateStore.State, DesiredState> build) {
        synchronized (file) {
            StateStore.State state = store.current();
            DesiredState base = build.apply(state);
            if (base.version() != state.controller().desiredVersion()) {
                throw new IllegalArgumentException("the desired state has a different version");
            }
            return file.current().map(r -> base.withRules(r.sha256(), r.text(), rulesRevision))
                    .orElseGet(() -> base.withRules(null, null, rulesRevision));
        }
    }

    private long advanceVersion() {
        while (true) {
            ControllerState before = store.current().controller();
            ControllerState next = new ControllerState(Math.addExact(before.desiredVersion(), 1), before.pendingCapture(), before.returnBarrier(),
                    before.counterHighWater(), before.sessionHighWater(), before.members(), before.releaseVersion());
            if (store.compareAndSetController(before, next)) {
                return next.desiredVersion();
            }
        }
    }
}
