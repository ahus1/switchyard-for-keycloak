// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/** Monotonic retry deadlines and pauses, independent of the wall clock used on the wire. */
class RetryTime {

    static final RetryTime SYSTEM = new RetryTime();

    long nanoTime() {
        return System.nanoTime();
    }

    long deadline(Duration timeout) {
        return nanoTime() + timeout.toNanos();
    }

    long jitter(long bound) {
        return ThreadLocalRandom.current().nextLong(bound);
    }

    void sleep(long millis) throws InterruptedException {
        Thread.sleep(millis);
    }
}
