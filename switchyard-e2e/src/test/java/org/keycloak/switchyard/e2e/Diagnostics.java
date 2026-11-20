// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import java.util.List;
import java.util.function.Supplier;

import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.TestWatcher;

/**
 * Prints the proxy status and the last container log lines when a test fails, before the environment is stopped, and fails the
 * class if a Keycloak container logged the capture check's marker during it (D-117).
 */
final class Diagnostics implements TestWatcher, AfterAllCallback {

    private final Supplier<String> report;

    Diagnostics(Supplier<String> report) {
        this.report = report;
    }

    @Override
    public void testFailed(ExtensionContext context, Throwable cause) {
        System.err.println("=== Diagnostics for failed test " + context.getDisplayName() + "\n" + report.get());
    }

    @Override
    public void afterAll(ExtensionContext context) {
        List<String> findings = SwitchyardEnvironment.captureCheckFindings();
        if (!findings.isEmpty()) {
            throw new AssertionError("Old capture paths captured users that no wrapper captured:\n" + String.join("\n", findings));
        }
    }
}
