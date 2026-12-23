// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.session;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collection;

import org.keycloak.Config;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.RealmModel;
import org.keycloak.models.session.UserSessionPersisterProvider;
import org.keycloak.models.session.UserSessionPersisterProviderFactory;
import org.keycloak.provider.ProviderFactory;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.Wrapping;
import org.keycloak.switchyard.spi.capture.WriterCapture;
import org.keycloak.switchyard.spi.singleuse.SwitchyardSingleUseObjectProviderFactory;

/**
 * Wraps the session persister for the two writes that raise no row events: the bulk refresh of session timestamps, which the writer capture
 * records, and the removal of every session of a realm, which it refuses while recording (R-SPI-119).
 */
public final class SwitchyardSessionPersisterProviderFactory implements UserSessionPersisterProviderFactory {

    /** Above Keycloak's JPA persister, whose order is 100. */
    static final int ORDER = Wrapping.ORDER + 50;

    private volatile String delegateId;

    @Override
    public UserSessionPersisterProvider create(KeycloakSession session) {
        KeycloakSessionFactory factory = session.getKeycloakSessionFactory();
        UserSessionPersisterProvider delegate = session.getProvider(UserSessionPersisterProvider.class, delegateId(factory));
        WriterCapture writer = SwitchyardSingleUseObjectProviderFactory.writer(factory);
        if (writer == null || delegate == null) {
            return delegate;
        }
        return (UserSessionPersisterProvider) Proxy.newProxyInstance(UserSessionPersisterProvider.class.getClassLoader(),
                new Class<?>[] {UserSessionPersisterProvider.class}, (proxy, method, args) -> invoke(session, writer, delegate, proxy, method, args));
    }

    private static Object invoke(KeycloakSession session, WriterCapture writer, UserSessionPersisterProvider delegate, Object proxy, Method method,
            Object[] args) throws Throwable {
        if (method.getDeclaringClass() == Object.class) {
            return switch (method.getName()) {
                case "equals" -> proxy == args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                default -> "Switchyard(" + delegate + ")";
            };
        }
        // both overloads remove every session of the realm
        if (method.getName().equals("removeUserSessions")) {
            writer.realmSessionsRemoved(session);
        }
        Object result;
        try {
            result = method.invoke(delegate, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
        if (method.getName().equals("updateLastSessionRefreshes") && args.length == 4 && session.getTransactionManager().isActive()) {
            @SuppressWarnings("unchecked")
            Collection<String> sessionIds = (Collection<String>) args[2];
            writer.sessionsRefreshed(session, ((RealmModel) args[0]).getId(), sessionIds, (Boolean) args[3]);
        }
        return result;
    }

    // another factory's postInit may create a provider before this factory's postInit has run
    private String delegateId(KeycloakSessionFactory factory) {
        String id = delegateId;
        if (id == null) {
            id = Wrapping.delegate(factory, UserSessionPersisterProvider.class, this).map(ProviderFactory::getId)
                    .orElseThrow(() -> new IllegalStateException("No session persister to wrap"));
            delegateId = id;
        }
        return id;
    }

    @Override
    public void init(Config.Scope config) {
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
        Wrapping.init(factory, UserSessionPersisterProvider.class, this).ifPresent(delegate -> delegateId = delegate.getId());
    }

    @Override
    public void close() {
    }

    @Override
    public String getId() {
        return Switchyard.PROVIDER_ID;
    }

    @Override
    public int order() {
        return ORDER;
    }
}
