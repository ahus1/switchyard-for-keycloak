// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import io.vertx.ext.web.Route;
import io.vertx.ext.web.Router;
import jakarta.inject.Inject;
import java.util.HashMap;
import org.junit.jupiter.api.Test;

@QuarkusTest
class SecretTest {

    @Inject
    BearerAuth auth;

    @Inject
    Router router;

    @Test
    void startupFailsWithoutSecret() {
        var properties = new HashMap<>(ConfigTest.REQUIRED);
        properties.remove("switchyard.secret");
        var e = assertThrows(RuntimeException.class, () -> ConfigTest.map(properties));
        assertTrue(e.getMessage().contains("switchyard.secret"), e.getMessage());
    }

    @Test
    void acceptsOnlyTheExactBearerSecret() {
        assertTrue(auth.matches("Bearer test-secret"));
        assertTrue(auth.matches("bearer test-secret"));
        assertFalse(auth.matches(null));
        assertFalse(auth.matches(""));
        assertFalse(auth.matches("test-secret"));
        assertFalse(auth.matches("Bearer "));
        assertFalse(auth.matches("Bearer test-secre"));
        assertFalse(auth.matches("Bearer test-secret "));
        assertFalse(auth.matches("Basic test-secret"));
    }

    @Test
    void mainRouterHasNoSwitchyardRoute() {
        for (Route route : router.getRoutes()) {
            String path = route.getPath();
            assertFalse(path != null && path.contains("switchyard"), path);
        }
    }
}
