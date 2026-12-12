// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import io.quarkus.test.junit.QuarkusTestProfile;

/** A test application in the proxy role, whose controller is the {@link StubController}; a test changes the state through {@link StubController#states()}. */
public class ProxyRoleProfile implements QuarkusTestProfile {

    private final String instanceId = "test-proxy-" + System.nanoTime();

    /** The options of the test beyond the proxy role's own. */
    protected Map<String, String> options() {
        return Map.of();
    }

    /** The operator's rules file that the controller serves to this proxy, or none. */
    protected Path rules() {
        return null;
    }

    @Override
    public final Map<String, String> getConfigOverrides() {
        StubController.useRules(rules());
        var all = new HashMap<String, String>();
        all.put("switchyard.role", "proxy");
        all.put("switchyard.controller.url", "http://localhost:" + StubController.PORT);
        all.put("switchyard.instance-id", instanceId);
        all.putAll(options());
        return all;
    }
}
