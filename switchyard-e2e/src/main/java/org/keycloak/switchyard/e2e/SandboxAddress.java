// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import java.net.URI;

/**
 * The host ports of the sandbox: the proxy's public listener, which is also the {@code --hostname} of both clusters,
 * and the direct listeners of {@code BLUE} and {@code GREEN} for their admin consoles (R-SBX-7).
 */
public record SandboxAddress(String host, int publicPort, int blueAdminPort, int greenAdminPort) {

    public static final String DEFAULT_PUBLIC_URL = "http://localhost:8080";

    /** The address for a public URL such as {@code http://localhost:8080}; the admin consoles use the next two ports. */
    public static SandboxAddress of(String publicUrl) {
        URI uri = URI.create(publicUrl);
        if (!"http".equals(uri.getScheme()) || uri.getHost() == null || uri.getPort() < 0) {
            throw new IllegalArgumentException("Expected a public URL like " + DEFAULT_PUBLIC_URL + ", got " + publicUrl);
        }
        return new SandboxAddress(uri.getHost(), uri.getPort(), uri.getPort() + 1, uri.getPort() + 2);
    }

    public String publicUrl() {
        return url(publicPort);
    }

    public String adminUrl(String cluster) {
        return url("BLUE".equals(cluster) ? blueAdminPort : greenAdminPort);
    }

    /** A Docker port binding; a loopback host binds to the loopback interface only, so the sandbox is not exposed. */
    String binding(int hostPort, int containerPort) {
        String ip = "localhost".equals(host) || host.startsWith("127.") ? "127.0.0.1" : "0.0.0.0";
        return ip + ":" + hostPort + ":" + containerPort;
    }

    private String url(int port) {
        return "http://" + host + ":" + port;
    }
}
