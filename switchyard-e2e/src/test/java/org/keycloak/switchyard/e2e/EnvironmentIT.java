// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.junit.jupiter.api.Test;

/**
 * Exploration test for the environment without the proxy (T-2); T-16 removes it once {@code EndToEndIT} covers it.
 */
class EnvironmentIT {

    @Test
    void startsOldClonesTheDatabaseAndStartsNew() {
        try (SwitchyardEnvironment environment = SwitchyardEnvironment.start("http://switchyard.test:8080", "http://host.testcontainers.internal:1/ingest")) {
            environment.cloneOldDatabase();
            environment.startNew();
            for (KeycloakNode node : new KeycloakNode[] {environment.oldNode(), environment.newNode()}) {
                assertNotNull(node.admin().get("/" + SwitchyardEnvironment.REALM), node.name() + " has the test realm");
                assertEquals(SwitchyardEnvironment.USERNAME,
                        node.admin().get("/" + SwitchyardEnvironment.REALM + "/users?exact=true&username=" + SwitchyardEnvironment.USERNAME)
                                .get(0).get("username").asText());
            }
        }
    }
}
