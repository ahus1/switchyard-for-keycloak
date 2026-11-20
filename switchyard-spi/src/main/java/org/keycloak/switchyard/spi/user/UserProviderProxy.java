// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.user;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;

import org.jboss.logging.Logger;
import org.keycloak.credential.UserCredentialStore;
import org.keycloak.models.RealmModel;

/**
 * Delegates every call to the wrapped user provider, reports the user of each listed write that took effect, and wraps each
 * user model it returns in a {@link UserModelProxy} (R-SPI-46, R-SPI-56, R-SPI-58, D-89, D-109, D-110).
 * A dynamic proxy implements every interface of the provider's class hierarchy, so Keycloak's casts to them behave as without the wrapper.
 */
final class UserProviderProxy implements InvocationHandler {

    private static final Logger LOG = Logger.getLogger(UserProviderProxy.class);

    static final WriteList WRITES = WriteList.userProvider();

    /** Receives the user of a write that took effect; the realm is {@code null} for a write that names none. */
    @FunctionalInterface
    interface Written {
        void user(RealmModel realm, String userId, boolean removed);
    }

    private final Object delegate;
    private final Written written;
    private final UnaryOperator<String> issuedCredentialOwner;

    private UserProviderProxy(Object delegate, Written written, UnaryOperator<String> issuedCredentialOwner) {
        this.delegate = delegate;
        this.written = written;
        this.issuedCredentialOwner = issuedCredentialOwner;
    }

    /**
     * The proxy over the delegate, or the delegate itself if it stores no credentials (R-SPI-50).
     */
    @SuppressWarnings("unchecked")
    static <T> T wrap(T delegate, Written written, UnaryOperator<String> issuedCredentialOwner) {
        if (!(delegate instanceof UserCredentialStore)) {
            return delegate;
        }
        Set<Class<?>> interfaces = new LinkedHashSet<>();
        for (Class<?> type = delegate.getClass(); type != null; type = type.getSuperclass()) {
            interfaces.addAll(List.of(type.getInterfaces()));
        }
        return (T) Proxy.newProxyInstance(delegate.getClass().getClassLoader(), interfaces.toArray(Class<?>[]::new),
                new UserProviderProxy(delegate, written, issuedCredentialOwner));
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        String name = method.getName();
        int count = args == null ? 0 : args.length;
        if (method.getDeclaringClass() == Object.class) {
            return switch (name) {
                case "equals" -> proxy == args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                default -> "Switchyard(" + delegate + ")";
            };
        }
        // Keycloak closes the delegate, which it registered in the session too.
        if (name.equals("close") && count == 0) {
            return null;
        }
        WriteList.Write write = WRITES.write(method);
        String owner = write != null && write.needsOwner() ? owner(args[0]) : null;
        Object result;
        try {
            result = method.invoke(delegate, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
        RealmModel realm = args != null && args.length > 0 && args[0] instanceof RealmModel named ? named : null;
        if (write != null && write.tookEffect(result)) {
            report(write, args, result, owner, realm);
        }
        // D-110: writes through a returned model, such as an edit in the admin console, reach the model, not the provider
        return UserModelProxy.wrapResult(result, realm, written);
    }

    // Read before the removal, which leaves nothing to read; a failure only loses the capture (C-5).
    private String owner(Object issuedCredentialId) {
        try {
            return issuedCredentialId instanceof String id ? issuedCredentialOwner.apply(id) : null;
        } catch (RuntimeException e) {
            LOG.warn("Could not look up the user of an issued verifiable credential", e);
            return null;
        }
    }

    // The write took effect, so a failure to record it must not fail Keycloak's request (C-5).
    private void report(WriteList.Write write, Object[] args, Object result, String owner, RealmModel realm) {
        try {
            String userId = write.userId(args, result, owner);
            if (userId != null) {
                written.user(realm, userId, write.delete());
            }
        } catch (RuntimeException e) {
            LOG.warn("Could not record a user write", e);
        }
    }
}
