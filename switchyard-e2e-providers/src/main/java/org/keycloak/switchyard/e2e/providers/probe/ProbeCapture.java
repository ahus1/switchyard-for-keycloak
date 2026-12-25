// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e.providers.probe;

import java.util.Arrays;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.keycloak.common.Version;
import org.keycloak.events.jpa.EventEntity;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserProvider;
import org.keycloak.models.jpa.session.PersistentClientSessionEntity;
import org.keycloak.models.jpa.session.PersistentUserSessionEntity;
import org.keycloak.models.session.UserSessionPersisterProvider;
import org.keycloak.storage.federated.UserFederatedStorageProvider;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.StoredEvent;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.spi.ItemCipher;
import org.keycloak.switchyard.spi.capture.ObligationCounter;
import org.keycloak.switchyard.spi.capture.RecordingDrain;
import org.keycloak.switchyard.spi.capture.WriterCapture;

/**
 * Drives a second writer capture (T-416) from the probe's wrappers and row listeners, beside the extension's own, so that a test chooses its
 * epoch and can make sealing fail. It records only while a test sets a recording view through {@link ProbeResource}; without one it collects
 * nothing.
 */
final class ProbeCapture {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final AtomicReference<CaptureRecord> VIEW = new AtomicReference<>();
    private static final AtomicBoolean FAIL_SEALING = new AtomicBoolean();
    private static volatile WriterCapture capture;

    private ProbeCapture() {
    }

    static void register(EntityManagerFactory emf) {
        ItemCipher cipher = new ItemCipher(ItemCipher.parseKey(System.getenv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__ENCRYPTION_KEY")));
        WriterCapture.Sealer sealer = (realm, epoch, obligationId, groupId, payload) -> {
            if (FAIL_SEALING.get()) {
                throw new IllegalStateException("probe sealing failure");
            }
            return cipher.seal(SwitchyardBatch.SCHEMA_VERSION, realm, Version.VERSION, epoch, obligationId, groupId, payload);
        };
        capture = new WriterCapture(ClusterName.valueOf(System.getenv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__CLUSTER")), cipher.keyId(), sealer,
                VIEW::get, new RecordingDrain(System::currentTimeMillis), new ObligationCounter(UUID.randomUUID()), System::currentTimeMillis,
                5_000);
        var registry = emf.unwrap(SessionFactoryImplementor.class).getEventEngine().getListenerRegistry();
        // Hibernate refuses a second listener of a class it has, and the extension registers its WriterRowListener
        Rows rows = new Rows();
        registry.appendListeners(EventType.POST_INSERT, rows);
        registry.appendListeners(EventType.POST_UPDATE, rows);
        registry.appendListeners(EventType.POST_DELETE, rows);
        registry.appendListeners(EventType.POST_INSERT, new Events());
    }

    static WriterCapture capture() {
        return capture;
    }

    /** Refuses a realm-wide session removal before the persister runs it (R-SPI-119). */
    static void before(KeycloakSession session, Class<?> spi, String method, Object[] args) {
        if (capture != null && spi == UserSessionPersisterProvider.class && method.equals("removeUserSessions")) {
            capture.realmSessionsRemoved(session);
        }
    }

    /** Collects the obligation of a provider write that has run. */
    static void after(KeycloakSession session, Class<?> spi, String method, Object[] args, Object result) {
        if (capture == null || args == null) {
            return;
        }
        String realmId = argument(args, RealmModel.class).map(RealmModel::getId).orElse(null);
        if (spi == UserProvider.class) {
            Optional<String> user = argument(args, UserModel.class).map(UserModel::getId);
            if (method.equals("removeUser")) {
                user.ifPresent(id -> capture.userRemoved(session, realmId, id));
            } else {
                user.or(() -> result instanceof UserModel model ? Optional.of(model.getId()) : Optional.empty())
                        .ifPresent(id -> capture.user(session, realmId, id));
            }
        } else if (spi == UserFederatedStorageProvider.class) {
            argument(args, String.class).ifPresent(id -> capture.federatedUser(session, realmId, id));
        } else if (spi == UserSessionPersisterProvider.class && method.equals("updateLastSessionRefreshes")) {
            @SuppressWarnings("unchecked")
            Collection<String> sessionIds = (Collection<String>) args[2];
            capture.sessionsRefreshed(session, realmId, sessionIds, (Boolean) args[3]);
        }
    }

    /** Collects a write through a user model. */
    static void user(KeycloakSession session, String userId) {
        if (capture != null) {
            capture.user(session, null, userId);
        }
    }

    private static <T> Optional<T> argument(Object[] args, Class<T> type) {
        return Arrays.stream(args).filter(type::isInstance).map(type::cast).findFirst();
    }

    static CaptureRecord view() {
        return VIEW.get();
    }

    static void record(String epoch, CaptureRoute route) {
        VIEW.set(new CaptureRecord(CaptureState.RECORDING, System.currentTimeMillis(), route, 2L, ClusterName.BLUE, epoch, null));
    }

    static void sleep() {
        VIEW.set(null);
        FAIL_SEALING.set(false);
    }

    static void failSealing(boolean fail) {
        FAIL_SEALING.set(fail);
    }

    /** A stored event cannot be read again once its writer committed, so it is sealed from the inserted row (R-SPI-108). */
    /** The probe's copy of the extension's WriterRowListener, which records into the probe's capture. */
    private static final class Rows implements PostInsertEventListener, PostUpdateEventListener, PostDeleteEventListener {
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
            if (event.getEntity() instanceof PersistentUserSessionEntity row && capture != null) {
                capture.sessionRemoved(event.getSession(), row.getRealmId(), row.getUserId(), row.getUserSessionId(), "1".equals(row.getOffline()));
            } else {
                row(event.getSession(), event.getEntity());
            }
        }

        @Override
        public boolean requiresPostCommitHandling(EntityPersister persister) {
            return false;
        }

        private static void row(SharedSessionContractImplementor source, Object entity) {
            if (capture == null) {
                return;
            }
            switch (entity) {
                case PersistentUserSessionEntity row -> capture.sessionRow(source, row.getRealmId(), row.getUserId(), row.getUserSessionId(),
                        "1".equals(row.getOffline()));
                case PersistentClientSessionEntity row -> capture.sessionRow(source, row.getRealmId(), null, row.getUserSessionId(),
                        "1".equals(row.getOffline()));
                default -> {
                }
            }
        }
    }

    private static final class Events implements PostInsertEventListener {
        @Override
        public void onPostInsert(PostInsertEvent event) {
            if (event.getEntity() instanceof EventEntity row && capture != null) {
                capture.sealed(event.getSession(), row.getRealmId(), new StoredEvent(new StoredEvent.Event(row.getId(), row.getTime(), row.getType(),
                        row.getRealmId(), row.getClientId(), row.getUserId(), row.getSessionId(), row.getIpAddress(), row.getError(), details(row))));
            }
        }

        @Override
        public boolean requiresPostCommitHandling(EntityPersister persister) {
            return false;
        }

        private static Map<String, String> details(EventEntity row) {
            try {
                return row.getDetailsJson() == null ? null : MAPPER.readValue(row.getDetailsJson(), new TypeReference<Map<String, String>>() {
                });
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
