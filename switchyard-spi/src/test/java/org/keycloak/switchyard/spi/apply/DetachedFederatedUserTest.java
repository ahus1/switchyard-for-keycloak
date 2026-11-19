// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.keycloak.models.UserModel;

class DetachedFederatedUserTest {

    private final UserModel user = DetachedFederatedUser.of("f:component:fred", "component");

    @Test
    void answersItsIdAndFederationLink() {
        assertEquals("f:component:fred", user.getId());
        assertEquals("component", user.getFederationLink());
        assertTrue(user.isFederated());
        assertEquals(DetachedFederatedUser.of("f:component:fred", "component"), user);
    }

    @Test
    void readsAreEmptyWithoutCallingTheFederation() {
        assertNull(user.getUsername());
        assertNull(user.getFirstAttribute("firstName"));
        assertTrue(user.getAttributes().isEmpty());
        assertEquals(0, user.getRoleMappingsStream().count());
        assertFalse(user.isEnabled());
    }

    @Test
    void writesThrow() {
        assertThrows(UnsupportedOperationException.class, () -> user.setSingleAttribute("firstName", "Fred"));
        assertThrows(UnsupportedOperationException.class, () -> user.addRequiredAction("VERIFY_EMAIL"));
        assertThrows(UnsupportedOperationException.class, () -> user.grantRole(null));
    }
}
