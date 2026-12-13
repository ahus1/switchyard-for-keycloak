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
import org.keycloak.models.RealmModel;

/**
 * Delegates every call to the wrapped federated storage and reports the user of each listed write that took effect
 * (R-SPI-60 … R-SPI-63, D-109, D-111).
 * A dynamic proxy implements every interface of the storage's class hierarchy, {@code UserCredentialStore} included.
 */
public final class FederatedStorageProxy implements InvocationHandler {

    private static final Logger LOG = Logger.getLogger(FederatedStorageProxy.class);

    static final WriteList WRITES = WriteList.federatedStorage();

    private final Object delegate;
    private final UserProviderProxy.Written written;
    private final UnaryOperator<String> issuedCredentialOwner;

    private FederatedStorageProxy(Object delegate, UserProviderProxy.Written written, UnaryOperator<String> issuedCredentialOwner) {
        this.delegate = delegate;
        this.written = written;
        this.issuedCredentialOwner = issuedCredentialOwner;
    }

    @SuppressWarnings("unchecked")
    static <T> T wrap(T delegate, UserProviderProxy.Written written, UnaryOperator<String> issuedCredentialOwner) {
        Set<Class<?>> interfaces = new LinkedHashSet<>();
        for (Class<?> type = delegate.getClass(); type != null; type = type.getSuperclass()) {
            interfaces.addAll(List.of(type.getInterfaces()));
        }
        return (T) Proxy.newProxyInstance(delegate.getClass().getClassLoader(), interfaces.toArray(Class<?>[]::new),
                new FederatedStorageProxy(delegate, written, issuedCredentialOwner));
    }

    /**
     * The federated storage under the wrapper, or the argument itself if it is not wrapped, so a read never passes the capture (R-SPI-64).
     */
    @SuppressWarnings("unchecked")
    public static <T> T unwrap(T storage) {
        if (storage != null && Proxy.isProxyClass(storage.getClass()) && Proxy.getInvocationHandler(storage) instanceof FederatedStorageProxy proxy) {
            return (T) proxy.delegate;
        }
        return storage;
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
        if (write != null && write.tookEffect(result)) {
            report(write, args, result, owner);
        }
        return result;
    }

    // Read before the removal, which leaves nothing to read; a failure only loses the capture (C-5).
    private String owner(Object issuedCredentialId) {
        try {
            return issuedCredentialId instanceof String id ? issuedCredentialOwner.apply(id) : null;
        } catch (RuntimeException e) {
            LOG.error("Could not look up the user of an issued verifiable credential; fix the cause and resync the affected user", e);
            return null;
        }
    }

    // The write took effect, so a failure to record it must not fail Keycloak's request (C-5).
    private void report(WriteList.Write write, Object[] args, Object result, String owner) {
        try {
            String userId = write.userId(args, result, owner);
            if (userId != null) {
                written.user(args.length > 0 && args[0] instanceof RealmModel realm ? realm : null, userId, write.delete());
            }
        } catch (RuntimeException e) {
            LOG.error("Could not record a write to federated storage; fix the cause and resync the affected user", e);
        }
    }
}
