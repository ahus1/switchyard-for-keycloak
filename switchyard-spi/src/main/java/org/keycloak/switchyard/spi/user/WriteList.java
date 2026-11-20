// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.user;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.keycloak.models.UserModel;

/**
 * The methods of a wrapped provider type by what they change: reads, writes with the argument that names the user, and
 * structural writes that capture nothing (D-109).
 * A method is a read if its name starts with {@code get}, {@code search}, {@code is} or {@code has}; the other methods must be listed.
 */
final class WriteList {

    private static final List<String> READ_PREFIXES = List.of("get", "search", "is", "has");

    /** Where the user ID of a write comes from. */
    enum Source { USER_ARGUMENT, ID_ARGUMENT, USER_OR_ID_ARGUMENT, USER_RESULT, USER_ID_OF_ARGUMENT, ISSUED_CREDENTIAL_OWNER }

    /**
     * One write: the user it names, whether it counts only when it answers {@code true}, and whether it removes the user.
     */
    record Write(Source source, int index, boolean ifTrue, boolean delete) {

        /**
         * The user of the write; for {@link Source#ISSUED_CREDENTIAL_OWNER}, the owner that the proxy looked up before the call.
         */
        String userId(Object[] args, Object result, String owner) {
            return switch (source) {
                case USER_ARGUMENT -> args[index] instanceof UserModel user ? user.getId() : null;
                case ID_ARGUMENT -> args[index] instanceof String id ? id : null;
                case USER_OR_ID_ARGUMENT -> args[index] instanceof UserModel user ? user.getId() : args[index] instanceof String id ? id : null;
                case USER_RESULT -> result instanceof UserModel user ? user.getId() : null;
                case USER_ID_OF_ARGUMENT -> userIdOf(args[index]);
                case ISSUED_CREDENTIAL_OWNER -> owner;
            };
        }

        /** Whether the proxy must look up the owner of the issued credential in the argument before the call removes it. */
        boolean needsOwner() {
            return source == Source.ISSUED_CREDENTIAL_OWNER;
        }

        boolean tookEffect(Object result) {
            return !ifTrue || Boolean.TRUE.equals(result);
        }

        // 26.8.2's IssuedVerifiableCredentialModel, which the baseline lacks (D-113)
        private static String userIdOf(Object model) {
            if (model == null) {
                return null;
            }
            try {
                return (String) model.getClass().getMethod("getUserId").invoke(model);
            } catch (ReflectiveOperationException | ClassCastException e) {
                return null;
            }
        }
    }

    private final Map<String, Write> writes = new HashMap<>();
    private final Set<String> structural = new LinkedHashSet<>();

    WriteList user(String name, int arity, int index) {
        return add(name, arity, new Write(Source.USER_ARGUMENT, index, false, false));
    }

    WriteList userIfTrue(String name, int arity, int index) {
        return add(name, arity, new Write(Source.USER_ARGUMENT, index, true, false));
    }

    WriteList id(String name, int arity, int index) {
        return add(name, arity, new Write(Source.ID_ARGUMENT, index, false, false));
    }

    WriteList idIfTrue(String name, int arity, int index) {
        return add(name, arity, new Write(Source.ID_ARGUMENT, index, true, false));
    }

    WriteList userOrId(String name, int arity, int index) {
        return add(name, arity, new Write(Source.USER_OR_ID_ARGUMENT, index, false, false));
    }

    WriteList userOrIdIfTrue(String name, int arity, int index) {
        return add(name, arity, new Write(Source.USER_OR_ID_ARGUMENT, index, true, false));
    }

    WriteList add(String name, int arity, Write write) {
        writes.put(name + "/" + arity, write);
        return this;
    }

    /** Methods that change no single user, by name and any arity. */
    WriteList structural(String... names) {
        structural.addAll(List.of(names));
        return this;
    }

    Write write(Method method) {
        return writes.get(method.getName() + "/" + method.getParameterCount());
    }

    /**
     * The methods of the type's interfaces that are in none of the lists, as {@code name/arity}, for the startup check.
     */
    Set<String> unlisted(Class<?> type) {
        Set<Class<?>> interfaces = new LinkedHashSet<>();
        Deque<Class<?>> pending = new ArrayDeque<>();
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            pending.addAll(List.of(current.getInterfaces()));
        }
        if (type.isInterface()) {
            pending.add(type);
        }
        while (!pending.isEmpty()) {
            Class<?> next = pending.poll();
            if (interfaces.add(next)) {
                pending.addAll(List.of(next.getInterfaces()));
            }
        }
        Set<String> unlisted = new TreeSet<>();
        for (Class<?> each : interfaces) {
            for (Method method : each.getMethods()) {
                if (!Modifier.isStatic(method.getModifiers()) && method.getDeclaringClass() != Object.class && !listed(method)) {
                    unlisted.add(method.getName() + "/" + method.getParameterCount());
                }
            }
        }
        return unlisted;
    }

    private boolean listed(Method method) {
        String name = method.getName();
        return read(name) || structural.contains(name) || write(method) != null;
    }

    static boolean read(String name) {
        return READ_PREFIXES.stream().anyMatch(prefix -> name.startsWith(prefix) && name.length() > prefix.length()
                && Character.isUpperCase(name.charAt(prefix.length())));
    }

    /**
     * The writes of {@code UserProvider} in 26.6.4 and 26.8.2 (D-109), with the credential writes of D-89 and D-90.
     */
    static WriteList userProvider() {
        return new WriteList()
                .add("addUser", 2, new Write(Source.USER_RESULT, 0, false, false))
                .add("addUser", 5, new Write(Source.USER_RESULT, 0, false, false))
                .add("removeUser", 2, new Write(Source.USER_ARGUMENT, 1, true, true))
                .user("setNotBeforeForUser", 3, 1)
                .user("addFederatedIdentity", 3, 1)
                .user("updateFederatedIdentity", 3, 1)
                .userIfTrue("removeFederatedIdentity", 3, 1)
                .id("addConsent", 3, 1)
                .id("updateConsent", 3, 1)
                .idIfTrue("revokeConsentForClient", 3, 1)
                .user("createCredential", 3, 1)
                .user("updateCredential", 3, 1)
                .userIfTrue("updateCredential", 4, 1)
                .userIfTrue("removeStoredCredential", 3, 1)
                .userIfTrue("moveCredentialTo", 4, 1)
                .id("addVerifiableCredential", 2, 0)
                .id("updateVerifiableCredential", 2, 0)
                .idIfTrue("removeVerifiableCredential", 2, 0)
                .add("addIssuedVerifiableCredential", 1, new Write(Source.USER_ID_OF_ARGUMENT, 0, false, false))
                .idIfTrue("removeIssuedVerifiableCredential", 2, 0)
                // the removal by issued credential ID alone names no user, so the proxy looks up its owner (D-113)
                .add("removeIssuedVerifiableCredential", 1, new Write(Source.ISSUED_CREDENTIAL_OWNER, 0, true, false))
                .structural("grantToAllUsers", "removeImportedUsers", "unlinkUsers", "preRemove", "removeExpiredIssuedVerifiableCredentials", "close");
    }

    /**
     * The writes of {@code UserFederatedStorageProvider} and {@code UserCredentialStore} in 26.6.4 and 26.8.2 (D-109, R-SPI-61 … R-SPI-63).
     * The credential writes take the user model or its ID at the same position; of the {@code preRemove} methods with two arguments,
     * only the one with a user names one, and it removes the user.
     */
    static WriteList federatedStorage() {
        return new WriteList()
                .id("setSingleAttribute", 4, 1)
                .id("setAttribute", 4, 1)
                .id("removeAttribute", 3, 1)
                .id("addFederatedIdentity", 3, 1)
                .id("updateFederatedIdentity", 3, 1)
                .idIfTrue("removeFederatedIdentity", 3, 1)
                .id("addConsent", 3, 1)
                .id("updateConsent", 3, 1)
                .idIfTrue("revokeConsentForClient", 3, 1)
                .id("setNotBeforeForUser", 3, 1)
                .id("joinGroup", 3, 1)
                .id("leaveGroup", 3, 1)
                .id("addRequiredAction", 3, 1)
                .id("removeRequiredAction", 3, 1)
                .id("grantRole", 3, 1)
                .id("deleteRoleMapping", 3, 1)
                .userOrId("createCredential", 3, 1)
                .userOrId("updateCredential", 3, 1)
                .userIfTrue("updateCredential", 4, 1)
                .userOrIdIfTrue("removeStoredCredential", 3, 1)
                .userIfTrue("moveCredentialTo", 4, 1)
                .add("preRemove", 2, new Write(Source.USER_ARGUMENT, 1, false, true))
                .id("addVerifiableCredential", 2, 0)
                .id("updateVerifiableCredential", 2, 0)
                .idIfTrue("removeVerifiableCredential", 2, 0)
                .add("addIssuedVerifiableCredential", 1, new Write(Source.USER_ID_OF_ARGUMENT, 0, false, false))
                .idIfTrue("removeIssuedVerifiableCredential", 2, 0)
                // the removal by issued credential ID alone names no user, so the proxy looks up its owner (D-113)
                .add("removeIssuedVerifiableCredential", 1, new Write(Source.ISSUED_CREDENTIAL_OWNER, 0, true, false))
                // R-SPI-63: the other preRemove methods follow frozen structural edits
                .structural("preRemove", "removeExpiredIssuedVerifiableCredentials", "close");
    }
}
