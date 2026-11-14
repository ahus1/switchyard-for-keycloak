// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.util.concurrent.atomic.AtomicLong;

/** A single-instance {@link Sequencer}; {@code seqId}s start at 1. */
public final class InMemorySequencer implements Sequencer {

    private final AtomicLong last = new AtomicLong();

    @Override
    public long next() {
        return last.incrementAndGet();
    }
}
