// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import java.util.function.Supplier;

import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.TestWatcher;

/**
 * Prints the proxy status and the last container log lines when a test fails, before the environment is stopped.
 */
final class Diagnostics implements TestWatcher {

    private final Supplier<String> report;

    Diagnostics(Supplier<String> report) {
        this.report = report;
    }

    @Override
    public void testFailed(ExtensionContext context, Throwable cause) {
        System.err.println("=== Diagnostics for failed test " + context.getDisplayName() + "\n" + report.get());
    }
}
