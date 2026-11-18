// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.user;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;

import org.jboss.logging.Logger;
import org.keycloak.credential.UserCredentialStore;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;

/**
 * Delegates every call to the wrapped user provider and reports its stored credential writes that took effect (R-SPI-46, R-SPI-48, D-89).
 * A dynamic proxy implements every interface of the provider's class hierarchy, so Keycloak's casts to them behave as without the wrapper.
 */
final class UserProviderProxy implements InvocationHandler {

    private static final Logger LOG = Logger.getLogger(UserProviderProxy.class);

    private final Object delegate;
    private final BiConsumer<RealmModel, UserModel> written;

    private UserProviderProxy(Object delegate, BiConsumer<RealmModel, UserModel> written) {
        this.delegate = delegate;
        this.written = written;
    }

    /**
     * The proxy over the delegate, or the delegate itself if it stores no credentials (R-SPI-50).
     *
     * @param written receives the realm and user of each write that took effect
     */
    @SuppressWarnings("unchecked")
    static <T> T wrap(T delegate, BiConsumer<RealmModel, UserModel> written) {
        if (!(delegate instanceof UserCredentialStore)) {
            return delegate;
        }
        Set<Class<?>> interfaces = new LinkedHashSet<>();
        for (Class<?> type = delegate.getClass(); type != null; type = type.getSuperclass()) {
            interfaces.addAll(List.of(type.getInterfaces()));
        }
        return (T) Proxy.newProxyInstance(delegate.getClass().getClassLoader(), interfaces.toArray(Class<?>[]::new),
                new UserProviderProxy(delegate, written));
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
        Object result;
        try {
            result = method.invoke(delegate, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
        if (written(name, count, result) && args[0] instanceof RealmModel realm && args[1] instanceof UserModel user) {
            report(realm, user);
        }
        return result;
    }

    // D-89, D-90: the compare-and-swap updateCredential has four parameters and answers whether it wrote
    private static boolean written(String name, int count, Object result) {
        return switch (name) {
            case "createCredential" -> count == 3;
            case "updateCredential" -> count == 3 || count == 4 && Boolean.TRUE.equals(result);
            case "removeStoredCredential" -> count == 3 && Boolean.TRUE.equals(result);
            case "moveCredentialTo" -> count == 4 && Boolean.TRUE.equals(result);
            default -> false;
        };
    }

    // The write took effect, so a failure to record it must not fail Keycloak's request (C-5).
    private void report(RealmModel realm, UserModel user) {
        try {
            written.accept(realm, user);
        } catch (RuntimeException e) {
            LOG.warn("Could not record a credential write", e);
        }
    }
}
