// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e.providers.probe;

import java.lang.reflect.Method;

import jakarta.persistence.EntityManagerFactory;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.engine.spi.SharedSessionContractImplementor;
import org.hibernate.event.service.spi.EventListenerRegistry;
import org.hibernate.event.spi.EventType;
import org.hibernate.event.spi.PostDeleteEvent;
import org.hibernate.event.spi.PostDeleteEventListener;
import org.hibernate.event.spi.PostInsertEvent;
import org.hibernate.event.spi.PostInsertEventListener;
import org.hibernate.event.spi.PostUpdateEvent;
import org.hibernate.event.spi.PostUpdateEventListener;
import org.hibernate.persister.entity.EntityPersister;
import org.keycloak.models.jpa.session.PersistentClientSessionEntity;
import org.keycloak.models.jpa.session.PersistentUserSessionEntity;

/**
 * Sees each insert, update and delete of a Keycloak entity that Hibernate flushes, and records a marker in the same transaction.
 */
final class ProbeRowListener implements PostInsertEventListener, PostUpdateEventListener, PostDeleteEventListener {

    static void register(EntityManagerFactory emf) {
        EventListenerRegistry registry = emf.unwrap(SessionFactoryImplementor.class).getEventEngine().getListenerRegistry();
        ProbeRowListener listener = new ProbeRowListener();
        registry.appendListeners(EventType.POST_INSERT, listener);
        registry.appendListeners(EventType.POST_UPDATE, listener);
        registry.appendListeners(EventType.POST_DELETE, listener);
    }

    @Override
    public void onPostInsert(PostInsertEvent event) {
        trace(event.getSession(), event.getEntity(), event.getId(), "INSERT");
    }

    @Override
    public void onPostUpdate(PostUpdateEvent event) {
        trace(event.getSession(), event.getEntity(), event.getId(), "UPDATE");
    }

    @Override
    public void onPostDelete(PostDeleteEvent event) {
        trace(event.getSession(), event.getEntity(), event.getId(), "DELETE");
    }

    @Override
    public boolean requiresPostCommitHandling(EntityPersister persister) {
        return false;
    }

    private static void trace(SharedSessionContractImplementor source, Object entity, Object id, String op) {
        if (!entity.getClass().getName().startsWith("org.keycloak.")) {
            return;
        }
        Probe.record(source, Probe.marker(entity.getClass().getSimpleName(), id(entity, id), owner(entity), op));
    }

    private static String id(Object entity, Object id) {
        return switch (entity) {
            case PersistentUserSessionEntity e -> e.getUserSessionId() + "/" + e.getOffline();
            case PersistentClientSessionEntity e -> e.getUserSessionId() + "/" + e.getClientId() + "/" + e.getOffline();
            default -> String.valueOf(id);
        };
    }

    // the user a row belongs to, so a test finds all writes of a scenario's user
    private static String owner(Object entity) {
        try {
            Method userId = method(entity, "getUserId");
            if (userId != null) {
                return (String) userId.invoke(entity);
            }
            Method user = method(entity, "getUser");
            if (user != null) {
                Object value = user.invoke(entity);
                return value == null ? null : String.valueOf(value.getClass().getMethod("getId").invoke(value));
            }
        } catch (ReflectiveOperationException | ClassCastException e) {
            return null;
        }
        return null;
    }

    private static Method method(Object entity, String name) {
        try {
            return entity.getClass().getMethod(name);
        } catch (NoSuchMethodException e) {
            return null;
        }
    }
}
