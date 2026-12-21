// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e.providers.probe;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.hibernate.engine.spi.SharedSessionContractImplementor;
import org.keycloak.Config;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserProvider;
import org.keycloak.models.UserProviderFactory;
import org.keycloak.models.session.UserSessionPersisterProvider;
import org.keycloak.models.session.UserSessionPersisterProviderFactory;
import org.keycloak.provider.EnvironmentDependentProviderFactory;
import org.keycloak.provider.Provider;
import org.keycloak.provider.ProviderFactory;
import org.keycloak.storage.federated.UserFederatedStorageProvider;
import org.keycloak.storage.federated.UserFederatedStorageProviderFactory;

/**
 * Wraps the session persister and the federated storage, whose bulk queries bypass Hibernate's entity events, and records a marker for
 * each write call in the caller's transaction.
 */
final class ProbeProviders {

    /**
     * Below the Switchyard extension's wrappers, order 100, so the extension stays the provider Keycloak selects and wraps the probe, and
     * above Keycloak's own factories; with the extension installed the probe sees the writes that the extension passes on.
     */
    static final int ORDER = 50;

    /** Above Keycloak's JPA persister, order 100, which the extension does not wrap, so the session persister Keycloak selects is the probe. */
    static final int PERSISTER_ORDER = 150;

    /** The ID of the Switchyard extension's wrappers, which the probe never wraps, as they wrap the probe. */
    private static final String SWITCHYARD = "switchyard";

    private static final Set<String> READS = Set.of("close", "equals", "hashCode", "toString");

    private ProbeProviders() {
    }

    static <T extends Provider> T wrap(Class<T> spi, T delegate, KeycloakSession session) {
        return spi.cast(proxy(delegate, (proxy, method, args) -> {
            String name = method.getName();
            if (method.getDeclaringClass() == Object.class) {
                return objectMethod(proxy, method, args, delegate);
            }
            // Keycloak closes the delegate, which it registered in the session too
            if (name.equals("close") && (args == null || args.length == 0)) {
                return null;
            }
            Probe.receipt(session);
            if (write(name) && !name.equals("close")) {
                record(session, spi.getSimpleName(), argument(args), owner(args), name);
                ProbeCapture.before(session, spi, name, args);
            }
            Object result = invoke(delegate, method, args);
            if (write(name)) {
                ProbeCapture.after(session, spi, name, args, result);
            }
            // writes through a returned user model, such as UserAdapter's bulk attribute removal, reach the model, not the provider
            return result instanceof UserModel user ? userModel(user, session) : result;
        }));
    }

    /** Records a CALL marker for every write through a user model, whose adapter may write with bulk statements no row event sees. */
    static UserModel userModel(UserModel delegate, KeycloakSession session) {
        if (Proxy.isProxyClass(delegate.getClass())) {
            return delegate;
        }
        return (UserModel) proxy(delegate, (proxy, method, args) -> {
            String name = method.getName();
            if (method.getDeclaringClass() == Object.class) {
                return switch (name) {
                    case "equals" -> delegate.equals(args[0]);
                    case "hashCode" -> delegate.hashCode();
                    default -> delegate.toString();
                };
            }
            if (write(name) && !name.startsWith("search") && !name.startsWith("has") && !name.equals("credentialManager")) {
                record(session, "UserModel", delegate.getId(), delegate.getId(), name);
                ProbeCapture.user(session, delegate.getId());
            }
            return invoke(delegate, method, args);
        });
    }

    private static boolean write(String name) {
        return !READS.contains(name) && !name.startsWith("get") && !name.startsWith("load") && !name.startsWith("find")
                && !name.startsWith("count") && !name.startsWith("is") && !name.startsWith("read") && !name.startsWith("lock")
                && !name.startsWith("search");
    }

    private static void record(KeycloakSession session, String entity, String entityId, String owner, String op) {
        SharedSessionContractImplementor source = session.getProvider(JpaConnectionProvider.class).getEntityManager()
                .unwrap(SharedSessionContractImplementor.class);
        Probe.record(source, Probe.marker(entity, entityId, owner, op));
    }

    private static Object proxy(Object delegate, InvocationHandler handler) {
        Set<Class<?>> interfaces = new LinkedHashSet<>();
        for (Class<?> type = delegate.getClass(); type != null; type = type.getSuperclass()) {
            interfaces.addAll(List.of(type.getInterfaces()));
        }
        return Proxy.newProxyInstance(delegate.getClass().getClassLoader(), interfaces.toArray(Class<?>[]::new), handler);
    }

    private static Object objectMethod(Object proxy, Method method, Object[] args, Object delegate) {
        return switch (method.getName()) {
            case "equals" -> proxy == args[0];
            case "hashCode" -> System.identityHashCode(proxy);
            default -> "Probe(" + delegate + ")";
        };
    }

    private static Object invoke(Object delegate, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(delegate, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private static String argument(Object[] args) {
        if (args == null) {
            return null;
        }
        return Arrays.stream(args).filter(String.class::isInstance).map(String.class::cast).findFirst()
                .orElseGet(() -> Arrays.stream(args).filter(RealmModel.class::isInstance).map(a -> ((RealmModel) a).getId()).findFirst().orElse(null));
    }

    private static String owner(Object[] args) {
        return args == null ? null
                : Arrays.stream(args).filter(UserModel.class::isInstance).map(a -> ((UserModel) a).getId()).findFirst().orElse(null);
    }

    static String delegate(KeycloakSessionFactory factory, Class<? extends Provider> spi, ProviderFactory<?> wrapper) {
        return factory.getProviderFactoriesStream(spi).filter(candidate -> candidate != wrapper && !candidate.getId().equals(SWITCHYARD))
                .max(Comparator.comparingInt(ProviderFactory::order)).map(ProviderFactory::getId)
                .orElseThrow(() -> new IllegalStateException("no " + spi.getSimpleName() + " to wrap"));
    }

    /** The session persister wrapper. */
    public static final class SessionPersister implements UserSessionPersisterProviderFactory, EnvironmentDependentProviderFactory {
        @Override
        public boolean isSupported(Config.Scope config) {
            return Probe.ACTIVE;
        }

        private volatile String delegate;

        @Override
        public UserSessionPersisterProvider create(KeycloakSession session) {
            if (delegate == null) {
                delegate = delegate(session.getKeycloakSessionFactory(), UserSessionPersisterProvider.class, this);
            }
            return wrap(UserSessionPersisterProvider.class, session.getProvider(UserSessionPersisterProvider.class, delegate), session);
        }

        @Override
        public void init(Config.Scope config) {
        }

        @Override
        public void postInit(KeycloakSessionFactory factory) {
        }

        @Override
        public void close() {
        }

        @Override
        public String getId() {
            return "switchyard-probe";
        }

        @Override
        public int order() {
            return PERSISTER_ORDER;
        }
    }

    /** The federated storage wrapper. */
    public static final class FederatedStorage implements UserFederatedStorageProviderFactory, EnvironmentDependentProviderFactory {
        @Override
        public boolean isSupported(Config.Scope config) {
            return Probe.ACTIVE;
        }

        private volatile String delegate;

        @Override
        public UserFederatedStorageProvider create(KeycloakSession session) {
            if (delegate == null) {
                delegate = delegate(session.getKeycloakSessionFactory(), UserFederatedStorageProvider.class, this);
            }
            return wrap(UserFederatedStorageProvider.class, session.getProvider(UserFederatedStorageProvider.class, delegate), session);
        }

        @Override
        public void init(Config.Scope config) {
        }

        @Override
        public void postInit(KeycloakSessionFactory factory) {
        }

        @Override
        public void close() {
        }

        @Override
        public String getId() {
            return "switchyard-probe";
        }

        @Override
        public int order() {
            return ORDER;
        }
    }

    /** The user provider wrapper. */
    public static final class Users implements UserProviderFactory<UserProvider>, EnvironmentDependentProviderFactory {
        @Override
        public boolean isSupported(Config.Scope config) {
            return Probe.ACTIVE;
        }

        private volatile String delegate;

        @Override
        public UserProvider create(KeycloakSession session) {
            if (delegate == null) {
                delegate = delegate(session.getKeycloakSessionFactory(), UserProvider.class, this);
            }
            return wrap(UserProvider.class, session.getProvider(UserProvider.class, delegate), session);
        }

        @Override
        public void init(Config.Scope config) {
        }

        @Override
        public void postInit(KeycloakSessionFactory factory) {
        }

        @Override
        public void close() {
        }

        @Override
        public String getId() {
            return "switchyard-probe";
        }

        @Override
        public int order() {
            return ORDER;
        }
    }
}
