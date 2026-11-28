// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;

import io.quarkus.test.junit.QuarkusTest;
import io.vertx.ext.web.Route;
import io.vertx.ext.web.Router;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.proxy.common.BearerAuth;
import org.keycloak.switchyard.proxy.common.ConfigTest;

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
    void refusesASecretShorterThan32BytesInUtf8() {
        for (String shortSecret : new String[] {"x".repeat(31), "ä".repeat(15) + "x", ""}) {
            var e = assertThrows(IllegalStateException.class, () -> new BearerAuth(shortSecret));
            assertTrue(e.getMessage().contains("switchyard.secret") && e.getMessage().contains("32"), e.getMessage());
            assertFalse(!shortSecret.isEmpty() && e.getMessage().contains(shortSecret), e.getMessage());
        }
    }

    @Test
    void acceptsASecretOfExactly32BytesInUtf8() {
        assertTrue(new BearerAuth("x".repeat(32)).matches("Bearer " + "x".repeat(32)));
        assertTrue(new BearerAuth("ä".repeat(16)).matches("Bearer " + "ä".repeat(16)));
    }

    @Test
    void acceptsOnlyTheExactBearerSecret() {
        assertTrue(auth.matches("Bearer test-secret-at-least-32-bytes-long"));
        assertTrue(auth.matches("bearer test-secret-at-least-32-bytes-long"));
        assertFalse(auth.matches(null));
        assertFalse(auth.matches(""));
        assertFalse(auth.matches("test-secret-at-least-32-bytes-long"));
        assertFalse(auth.matches("Bearer "));
        assertFalse(auth.matches("Bearer test-secret-at-least-32-bytes-lon"));
        assertFalse(auth.matches("Bearer test-secret-at-least-32-bytes-long "));
        assertFalse(auth.matches("Basic test-secret-at-least-32-bytes-long"));
    }

    @Test
    void mainRouterHasNoSwitchyardRoute() {
        for (Route route : router.getRoutes()) {
            String path = route.getPath();
            assertFalse(path != null && path.contains("switchyard"), path);
        }
    }
}
