// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;

/** The span exporter that Quarkus uses while a test enables tracing; it stays empty while tracing is disabled. */
class SpanExporterProducer {

    @Produces
    @Singleton
    InMemorySpanExporter exporter() {
        return InMemorySpanExporter.create();
    }
}
