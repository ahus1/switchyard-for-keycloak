// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import org.testcontainers.containers.GenericContainer;

/**
 * A public proxy container of the environment, reachable from the test JVM through mapped ports (D-10).
 */
public final class ProxyNode {

    private final GenericContainer<?> container;
    private final String publicUrl;

    ProxyNode(GenericContainer<?> container) {
        this.container = container;
        this.publicUrl = "http://" + container.getHost() + ":" + container.getMappedPort(8080);
    }

    /** The public listener as mapped to the test JVM; it is also the {@code --hostname} of both clusters. */
    public String publicUrl() {
        return publicUrl;
    }

    /** The public proxy's health and metrics listener. */
    public String metricsUrl() {
        return "http://" + container.getHost() + ":" + container.getMappedPort(9000);
    }

    /** The proxy's log. */
    public String logs() {
        return container.getLogs();
    }

    GenericContainer<?> container() {
        return container;
    }
}
