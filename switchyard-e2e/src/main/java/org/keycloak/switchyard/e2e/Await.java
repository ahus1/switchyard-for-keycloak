// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import java.time.Duration;
import java.util.function.BooleanSupplier;

/**
 * Polls for an observable condition with a bounded timeout (C-15).
 */
public final class Await {

    private Await() {
    }

    public static void until(Duration timeout, String description, BooleanSupplier condition) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Timed out after " + timeout + " waiting for " + description);
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while waiting for " + description, e);
            }
        }
    }
}
