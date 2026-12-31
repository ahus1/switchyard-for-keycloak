// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import java.net.URI;

/**
 * The host ports of the sandbox: the proxy's public listener, which is also the {@code --hostname} of both clusters,
 * the direct listeners of {@code BLUE} and {@code GREEN} for their admin consoles (R-SBX-7), the Jaeger UI (D-82),
 * the proxy's management interface, the LDAP directory (D-121), Prometheus and Grafana (R-SBX-24), and the databases of {@code BLUE} and
 * {@code GREEN} (R-SBX-33).
 */
public record SandboxAddress(String host, int publicPort, int blueAdminPort, int greenAdminPort, int jaegerPort, int managementPort, int ldapPort, int prometheusPort,
        int grafanaPort, int blueDatabasePort, int greenDatabasePort) {

    public static final String DEFAULT_PUBLIC_URL = "http://localhost:8080";

    /** The address for a public URL such as {@code http://localhost:8080}; the admin consoles use the next two ports, the Jaeger UI the third,
     * the proxy's management interface the fourth, the LDAP directory the fifth,
     * after the three debug ports Prometheus the ninth and Grafana the tenth, and the databases of {@code BLUE} and {@code GREEN} the eleventh and twelfth. */
    public static SandboxAddress of(String publicUrl) {
        URI uri = URI.create(publicUrl);
        if (!"http".equals(uri.getScheme()) || uri.getHost() == null || uri.getPort() < 0) {
            throw new IllegalArgumentException("Expected a public URL like " + DEFAULT_PUBLIC_URL + ", got " + publicUrl);
        }
        return new SandboxAddress(uri.getHost(), uri.getPort(), uri.getPort() + 1, uri.getPort() + 2, uri.getPort() + 3, uri.getPort() + 4, uri.getPort() + 5,
                uri.getPort() + 9, uri.getPort() + 10, uri.getPort() + 11, uri.getPort() + 12);
    }

    public String publicUrl() {
        return url(publicPort);
    }

    public String jaegerUrl() {
        return url(jaegerPort);
    }

    public String prometheusUrl() {
        return url(prometheusPort);
    }

    public String grafanaUrl() {
        return url(grafanaPort);
    }

    public String managementUrl() {
        return url(managementPort);
    }

    public String ldapUrl() {
        return "ldap://" + host + ":" + ldapPort;
    }

    public int databasePort(String cluster) {
        return "BLUE".equals(cluster) ? blueDatabasePort : greenDatabasePort;
    }

    public String jdbcUrl(String cluster, String database) {
        return "jdbc:postgresql://" + host + ":" + databasePort(cluster) + "/" + database;
    }

    public String adminUrl(String cluster) {
        return url("BLUE".equals(cluster) ? blueAdminPort : greenAdminPort);
    }

    /** The host port of a debugger for {@code BLUE}, {@code GREEN} or the proxy, after the sandbox's other ports (R-SBX-13). */
    public int debugPort(String component) {
        return publicPort + switch (component) {
            case "BLUE" -> 6;
            case "GREEN" -> 7;
            case "proxy" -> 8;
            default -> throw new IllegalArgumentException("No debug port for " + component);
        };
    }

    /** Whether the sandbox binds to the loopback interface only, so no one else reaches it. */
    public boolean loopback() {
        return "localhost".equals(host) || host.startsWith("127.");
    }

    /** A Docker port binding; a loopback host binds to the loopback interface only, so the sandbox is not exposed. */
    String binding(int hostPort, int containerPort) {
        String ip = loopback() ? "127.0.0.1" : "0.0.0.0";
        return ip + ":" + hostPort + ":" + containerPort;
    }

    private String url(int port) {
        return "http://" + host + ":" + port;
    }
}
