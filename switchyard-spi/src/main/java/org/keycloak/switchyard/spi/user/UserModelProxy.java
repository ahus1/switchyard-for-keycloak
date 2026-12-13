// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.user;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.jboss.logging.Logger;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;

/**
 * Delegates every call to a user model that the wrapped user provider returned, and reports the model's user after each
 * call that is not a read (R-SPI-58, D-109, D-110).
 * {@code equals}, {@code hashCode} and {@code toString} delegate to the model, so the ID equality of Keycloak's adapters stays symmetric.
 */
final class UserModelProxy implements InvocationHandler {

    private static final Logger LOG = Logger.getLogger(UserModelProxy.class);

    private final UserModel delegate;
    private final RealmModel realm;
    private final UserProviderProxy.Written written;

    private UserModelProxy(UserModel delegate, RealmModel realm, UserProviderProxy.Written written) {
        this.delegate = delegate;
        this.realm = realm;
        this.written = written;
    }

    /**
     * Wraps a returned user model, alone or in a stream, list, set or other collection; any other value passes unchanged.
     * The realm is the one the provider call named, or {@code null}.
     */
    static Object wrapResult(Object result, RealmModel realm, UserProviderProxy.Written written) {
        if (result instanceof UserModel user) {
            return wrap(user, realm, written);
        }
        if (result instanceof Stream<?> stream) {
            return stream.map(each -> wrapElement(each, realm, written));
        }
        if (result instanceof List<?> list) {
            List<Object> wrapped = new ArrayList<>(list.size());
            list.forEach(each -> wrapped.add(wrapElement(each, realm, written)));
            return wrapped;
        }
        if (result instanceof Set<?> set) {
            Set<Object> wrapped = new LinkedHashSet<>();
            set.forEach(each -> wrapped.add(wrapElement(each, realm, written)));
            return wrapped;
        }
        if (result instanceof Collection<?> collection) {
            List<Object> wrapped = new ArrayList<>(collection.size());
            collection.forEach(each -> wrapped.add(wrapElement(each, realm, written)));
            return wrapped;
        }
        return result;
    }

    private static Object wrapElement(Object element, RealmModel realm, UserProviderProxy.Written written) {
        return element instanceof UserModel user ? wrap(user, realm, written) : element;
    }

    static UserModel wrap(UserModel delegate, RealmModel realm, UserProviderProxy.Written written) {
        if (Proxy.isProxyClass(delegate.getClass()) && Proxy.getInvocationHandler(delegate) instanceof UserModelProxy) {
            return delegate;
        }
        Set<Class<?>> interfaces = new LinkedHashSet<>();
        for (Class<?> type = delegate.getClass(); type != null; type = type.getSuperclass()) {
            interfaces.addAll(List.of(type.getInterfaces()));
        }
        interfaces.add(UserModel.class);
        return (UserModel) Proxy.newProxyInstance(delegate.getClass().getClassLoader(), interfaces.toArray(Class<?>[]::new),
                new UserModelProxy(delegate, realm, written));
    }

    /** A read changes nothing: a name starting with {@code get}, {@code search}, {@code is} or {@code has}, or {@code credentialManager}, whose writes reach the provider. */
    static boolean read(Method method) {
        return WriteList.read(method.getName()) || method.getName().equals("credentialManager");
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if (method.getDeclaringClass() == Object.class) {
            return switch (method.getName()) {
                case "equals" -> delegate.equals(args[0]);
                case "hashCode" -> delegate.hashCode();
                default -> delegate.toString();
            };
        }
        Object result;
        try {
            result = method.invoke(delegate, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
        if (!read(method)) {
            report();
        }
        return result;
    }

    // The write took effect, so a failure to record it must not fail Keycloak's request (C-5).
    private void report() {
        try {
            String userId = delegate.getId();
            if (userId != null) {
                written.user(realm, userId, false);
            }
        } catch (RuntimeException e) {
            LOG.error("Could not record a user write; fix the cause and resync the affected user", e);
        }
    }
}
