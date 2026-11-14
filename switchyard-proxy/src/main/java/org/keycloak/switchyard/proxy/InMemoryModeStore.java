// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/** A single-instance {@link ModeStore}. */
public final class InMemoryModeStore implements ModeStore {

    private final AtomicReference<Mode> mode;

    public InMemoryModeStore(Mode initial) {
        this.mode = new AtomicReference<>(Objects.requireNonNull(initial));
    }

    @Override
    public Mode current() {
        return mode.get();
    }

    @Override
    public boolean compareAndSet(Mode expected, Mode next) {
        return mode.compareAndSet(Objects.requireNonNull(expected), Objects.requireNonNull(next));
    }
}
