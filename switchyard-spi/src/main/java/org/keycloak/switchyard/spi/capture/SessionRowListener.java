// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.util.Objects;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.event.spi.EventType;
import org.hibernate.event.spi.PostUpdateEvent;
import org.hibernate.event.spi.PostUpdateEventListener;
import org.hibernate.persister.entity.EntityPersister;
import org.jboss.logging.Logger;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.jpa.session.PersistentClientSessionEntity;
import org.keycloak.models.jpa.session.PersistentUserSessionEntity;
import org.keycloak.models.utils.KeycloakModelUtils;

/**
 * Sees each update of a user session's row and of its client sessions' rows, and hands a session whose state, notes or client
 * session action changed to the event listener, which sends it once the request's session closes (R-SML-3, D-184).
 * Keycloak fires no event for these changes, for example when a logout starts (KF-17).
 */
public final class SessionRowListener implements PostUpdateEventListener {

    private static final Logger LOG = Logger.getLogger(SessionRowListener.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String DATA = "data";

    private final Dispatcher dispatcher;

    private SessionRowListener(Dispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    /** Adds the listener to Keycloak's persistence unit, as Keycloak adds its own listeners at startup. */
    public static void register(KeycloakSessionFactory factory, Dispatcher dispatcher) {
        KeycloakModelUtils.runJobInTransaction(factory, session -> {
            EntityManagerFactory emf = session.getProvider(JpaConnectionProvider.class).getEntityManager().getEntityManagerFactory();
            emf.unwrap(SessionFactoryImplementor.class).getEventEngine().getListenerRegistry()
                    .appendListeners(EventType.POST_UPDATE, new SessionRowListener(dispatcher));
        });
    }

    @Override
    public void onPostUpdate(PostUpdateEvent event) {
        if (!dispatcher.capturing()) {
            return;
        }
        // Keycloak's write must never fail because of the capture.
        try {
            switch (event.getEntity()) {
                case PersistentUserSessionEntity entity -> {
                    if (changed(event, "state", "notes")) {
                        CaptureContext.sessionChanged(dispatcher, entity.getRealmId(), entity.getUserId(), entity.getUserSessionId(),
                                offline(entity.getOffline()));
                    }
                }
                case PersistentClientSessionEntity entity -> {
                    if (changed(event, "action")) {
                        CaptureContext.sessionChanged(dispatcher, entity.getRealmId(), null, entity.getUserSessionId(), offline(entity.getOffline()));
                    }
                }
                default -> {
                }
            }
        } catch (RuntimeException e) {
            LOG.errorf("Cannot capture the change of a user session row: %s; fix the cause and resync the affected session", e.toString());
        }
    }

    @Override
    public boolean requiresPostCommitHandling(EntityPersister persister) {
        return false;
    }

    // Timestamps change with every refresh and are left out, so only a change of the given fields of the row's JSON data counts.
    private static boolean changed(PostUpdateEvent event, String... fields) {
        int index = index(event.getPersister());
        Object[] old = event.getOldState();
        if (index < 0 || old == null) {
            return true;
        }
        Object before = old[index];
        Object after = event.getState()[index];
        if (Objects.equals(before, after)) {
            return false;
        }
        JsonNode previous = read(before);
        JsonNode current = read(after);
        for (String field : fields) {
            if (!Objects.equals(previous.get(field), current.get(field))) {
                return true;
            }
        }
        return false;
    }

    private static int index(EntityPersister persister) {
        String[] names = persister.getPropertyNames();
        for (int i = 0; i < names.length; i++) {
            if (DATA.equals(names[i])) {
                return i;
            }
        }
        return -1;
    }

    private static JsonNode read(Object data) {
        if (data == null) {
            return MAPPER.createObjectNode();
        }
        try {
            return MAPPER.readTree(data.toString());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("the row's data is not JSON", e);
        }
    }

    // JpaSessionUtil.offlineToString
    private static boolean offline(String flag) {
        return "1".equals(flag);
    }
}
