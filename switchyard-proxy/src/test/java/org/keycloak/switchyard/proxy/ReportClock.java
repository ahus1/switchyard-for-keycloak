// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** Current timestamps for fake node reports, increasing even within one millisecond. */
public final class ReportClock {

    private final LongSupplier clock;
    private final AtomicLong sentAt = new AtomicLong();

    public ReportClock() {
        this(System::currentTimeMillis);
    }

    ReportClock(LongSupplier clock) {
        this.clock = clock;
    }

    public long next() {
        return sentAt.updateAndGet(previous -> Math.max(previous + 1, clock.getAsLong()));
    }
}
