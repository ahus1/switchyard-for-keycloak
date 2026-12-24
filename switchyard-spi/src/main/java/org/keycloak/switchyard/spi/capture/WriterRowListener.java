// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import jakarta.persistence.EntityManagerFactory;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.engine.spi.SharedSessionContractImplementor;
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
 * Sees every insert, update and delete of a user or client session row that Hibernate flushes, including a change of its timestamps only,
 * and records the session as an obligation of the transaction that writes the row (D-369); a deleted user session row seals its logout (D-380).
 */
public final class WriterRowListener implements PostInsertEventListener, PostUpdateEventListener, PostDeleteEventListener {

    private final WriterCapture capture;

    private WriterRowListener(WriterCapture capture) {
        this.capture = capture;
    }

    /** Adds the listener to Keycloak's persistence unit. */
    public static void register(EntityManagerFactory emf, WriterCapture capture) {
        var registry = emf.unwrap(SessionFactoryImplementor.class).getEventEngine().getListenerRegistry();
        WriterRowListener listener = new WriterRowListener(capture);
        registry.appendListeners(EventType.POST_INSERT, listener);
        registry.appendListeners(EventType.POST_UPDATE, listener);
        registry.appendListeners(EventType.POST_DELETE, listener);
    }

    @Override
    public void onPostInsert(PostInsertEvent event) {
        row(event.getSession(), event.getEntity());
    }

    @Override
    public void onPostUpdate(PostUpdateEvent event) {
        row(event.getSession(), event.getEntity());
    }

    @Override
    public void onPostDelete(PostDeleteEvent event) {
        if (event.getEntity() instanceof PersistentUserSessionEntity row) {
            capture.sessionRemoved(event.getSession(), row.getRealmId(), row.getUserId(), row.getUserSessionId(), offline(row.getOffline()));
        } else {
            row(event.getSession(), event.getEntity());
        }
    }

    @Override
    public boolean requiresPostCommitHandling(EntityPersister persister) {
        return false;
    }

    // a failure propagates and fails the writer's flush, so its transaction never commits the row without the obligation (R-SPI-108)
    private void row(SharedSessionContractImplementor source, Object entity) {
        switch (entity) {
            case PersistentUserSessionEntity row -> capture.sessionRow(source, row.getRealmId(), row.getUserId(), row.getUserSessionId(),
                    offline(row.getOffline()));
            case PersistentClientSessionEntity row -> capture.sessionRow(source, row.getRealmId(), null, row.getUserSessionId(), offline(row.getOffline()));
            default -> {
            }
        }
    }

    // JpaSessionUtil.offlineToString
    private static boolean offline(String flag) {
        return "1".equals(flag);
    }
}
