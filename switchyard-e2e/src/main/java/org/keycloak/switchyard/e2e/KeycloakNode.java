// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import org.testcontainers.containers.GenericContainer;

/**
 * One running Keycloak cluster of the environment, reachable from the test JVM through mapped ports.
 */
public final class KeycloakNode {

    private final String name;
    private final String version;
    private final GenericContainer<?> container;
    private final AdminClient admin;

    KeycloakNode(String name, String version, GenericContainer<?> container, String adminPassword) {
        this.name = name;
        this.version = version;
        this.container = container;
        this.admin = new AdminClient(baseUrl(), adminPassword);
    }

    public String name() {
        return name;
    }

    public String version() {
        return version;
    }

    /** The node's HTTP listener as mapped to the test JVM. */
    public String baseUrl() {
        return "http://" + container.getHost() + ":" + container.getMappedPort(8080);
    }

    /** The node's management interface as mapped to the test JVM. */
    public String managementUrl() {
        return "http://" + container.getHost() + ":" + container.getMappedPort(9000);
    }

    public AdminClient admin() {
        return admin;
    }

    public String logs() {
        return container.getLogs();
    }

    GenericContainer<?> container() {
        return container;
    }
}
