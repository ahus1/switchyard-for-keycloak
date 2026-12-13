// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

final class FakeRetryTime extends RetryTime {

    private final AtomicLong nanos = new AtomicLong();

    void advance(Duration duration) {
        nanos.addAndGet(duration.toNanos());
    }

    @Override
    long nanoTime() {
        return nanos.get();
    }

    @Override
    long jitter(long bound) {
        return bound - 1;
    }

    @Override
    void sleep(long millis) {
        nanos.addAndGet(Math.max(1, TimeUnit.MILLISECONDS.toNanos(millis)));
    }
}
