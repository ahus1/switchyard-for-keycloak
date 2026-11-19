// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.user;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;

class UserModelProxyTest {

    private static final RealmModel REALM = (RealmModel) Proxy.newProxyInstance(RealmModel.class.getClassLoader(),
            new Class<?>[] {RealmModel.class}, (proxy, method, args) -> null);

    // R-SPI-58, D-109: every method of UserModel that is not a read is a write
    @Test
    void reportsTheUserAfterEveryMethodButTheReads() throws Exception {
        List<String> reported = new ArrayList<>();
        UserModel wrapped = UserModelProxy.wrap(model("user-1"), REALM, (realm, userId, removed) -> {
            assertSame(REALM, realm);
            assertEquals(false, removed);
            reported.add(userId);
        });
        List<String> writes = new ArrayList<>();
        List<String> reads = new ArrayList<>();
        for (Method method : UserModel.class.getMethods()) {
            if (Modifier.isStatic(method.getModifiers())) {
                continue;
            }
            reported.clear();
            method.invoke(wrapped, arguments(method));
            boolean read = UserModelProxy.read(method);
            (read ? reads : writes).add(method.getName());
            assertEquals(read ? List.of() : List.of("user-1"), reported, method.toString());
        }
        assertTrue(writes.containsAll(List.of("setUsername", "setEnabled", "setSingleAttribute", "setAttribute", "removeAttribute",
                "addRequiredAction", "removeRequiredAction", "setFirstName", "setLastName", "setEmail", "setEmailVerified",
                "joinGroup", "leaveGroup", "grantRole", "deleteRoleMapping", "setCreatedTimestamp", "setFederationLink",
                "setServiceAccountClientLink")), writes.toString());
        assertTrue(reads.containsAll(List.of("getId", "getAttributes", "getGroupsStream", "getRoleMappingsStream", "hasRole", "hasDirectRole",
                "isMemberOf", "isEnabled", "credentialManager")), reads.toString());
    }

    @Test
    void reportsNoWriteThatThrows() {
        List<String> reported = new ArrayList<>();
        UserModel failing = (UserModel) Proxy.newProxyInstance(UserModel.class.getClassLoader(), new Class<?>[] {UserModel.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("getId")) {
                        return "user-1";
                    }
                    throw new IllegalStateException("read-only");
                });
        UserModel wrapped = UserModelProxy.wrap(failing, REALM, (realm, userId, removed) -> reported.add(userId));
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> wrapped.setEnabled(false));
        assertEquals("read-only", e.getMessage());
        assertEquals(List.of(), reported);
    }

    private static Object[] arguments(Method method) {
        Class<?>[] types = method.getParameterTypes();
        Object[] arguments = new Object[types.length];
        for (int i = 0; i < types.length; i++) {
            arguments[i] = defaultValue(types[i]);
        }
        return arguments;
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) {
            return false;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == int.class) {
            return 0;
        }
        return null;
    }

    /** A user model that compares equal by ID, like Keycloak's adapters, and answers defaults otherwise. */
    static UserModel model(String id) {
        return (UserModel) Proxy.newProxyInstance(UserModel.class.getClassLoader(), new Class<?>[] {UserModel.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getId" -> id;
                    case "equals" -> args[0] instanceof UserModel other && id.equals(other.getId());
                    case "hashCode" -> id.hashCode();
                    case "toString" -> "model " + id;
                    case "getAttributes" -> Map.of();
                    default -> defaultValue(method.getReturnType());
                });
    }
}
