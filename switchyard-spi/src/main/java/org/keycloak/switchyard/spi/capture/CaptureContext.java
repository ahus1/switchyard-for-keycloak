// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.keycloak.events.Event;
import org.keycloak.models.AbstractKeycloakTransaction;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.storage.UserStoragePrivateUtil;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.UserLocks;

/**
 * The capture targets of one realm in one transaction, and the hooks that turn them into one batch (C-3, C-4).
 * {@code onEvent} only records targets; the prepare hook reads and serializes, the after-completion hook sends.
 */
public final class CaptureContext {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private enum Kind { USER, SESSION, LOGOUT }

    private record Target(Kind kind, String userId, String sessionId) {
    }

    private final KeycloakSession session;
    private final Dispatcher dispatcher;
    private final String realmId;
    // Keyed by entity, so a later capture keeps the position of the first one (R-SPI-9).
    private final Map<String, Target> targets = new LinkedHashMap<>();
    private UserLocks.Held held;
    private BatchSummary summary;
    private byte[] body;

    private CaptureContext(KeycloakSession session, Dispatcher dispatcher, String realmId) {
        this.session = session;
        this.dispatcher = dispatcher;
        this.realmId = realmId;
    }

    /**
     * Records the targets of a successful event (R-SPI-1 … R-SPI-4); ignores other events.
     */
    public static void record(KeycloakSession session, Dispatcher dispatcher, Event event) {
        if (session.getAttribute(Switchyard.MIRROR_INBOUND_APPLY) != null || event.getError() != null || event.getType() == null
                || event.getUserId() == null || event.getSessionId() == null || event.getRealmId() == null) {
            return;
        }
        switch (event.getType()) {
            case LOGIN, CODE_TO_TOKEN -> of(session, dispatcher, event.getRealmId()).captureUser(event.getUserId()).captureSession(event, Kind.SESSION);
            case REFRESH_TOKEN -> of(session, dispatcher, event.getRealmId()).captureSession(event, Kind.SESSION);
            case LOGOUT -> of(session, dispatcher, event.getRealmId()).captureSession(event, Kind.LOGOUT);
            default -> {
            }
        }
    }

    private static CaptureContext of(KeycloakSession session, Dispatcher dispatcher, String realmId) {
        String attribute = CaptureContext.class.getName() + "." + realmId;
        CaptureContext context = session.getAttribute(attribute, CaptureContext.class);
        if (context == null) {
            context = new CaptureContext(session, dispatcher, realmId);
            session.setAttribute(attribute, context);
            session.getTransactionManager().enlistPrepare(context.new Prepare());
            session.getTransactionManager().enlistAfterCompletion(context.new AfterCompletion());
        }
        return context;
    }

    private CaptureContext captureUser(String userId) {
        targets.putIfAbsent("user:" + userId, new Target(Kind.USER, userId, null));
        return this;
    }

    private CaptureContext captureSession(Event event, Kind kind) {
        targets.put("session:" + event.getSessionId(), new Target(kind, event.getUserId(), event.getSessionId()));
        return this;
    }

    private void prepare() {
        Set<String> userIds = new LinkedHashSet<>();
        targets.values().forEach(target -> userIds.add(target.userId()));
        held = dispatcher.locks().acquire(userIds, dispatcher.config().dispatchTimeout());
        RealmModel realm = session.realms().getRealm(realmId);
        try {
            List<SwitchyardPayload> items = read(realm);
            if (items.isEmpty()) {
                release();
                return;
            }
            UUID batchId = UUID.randomUUID();
            SwitchyardBatch batch = new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, batchId, dispatcher.config().cluster(), realm.getName(),
                    System.currentTimeMillis(), userIds(items), sessionIds(items), items, null);
            body = MAPPER.writeValueAsBytes(batch);
            summary = BatchSummary.of(batchId, realm.getName(), items);
        } catch (RuntimeException | JsonProcessingException e) {
            release();
            dispatcher.captureFailed(realm == null ? realmId : realm.getName(), targets.keySet().toString(),
                    e instanceof RuntimeException r ? r : new IllegalStateException(e));
        }
    }

    private static List<String> userIds(List<SwitchyardPayload> items) {
        return items.stream().map(SwitchyardPayload::userId).filter(Objects::nonNull).distinct().toList();
    }

    // C-8: the proxy orders batches that share a session as it does for a user
    private static List<String> sessionIds(List<SwitchyardPayload> items) {
        return items.stream()
                .map(item -> switch (item) {
                    case SessionSync sync -> sync.sessionId();
                    case SessionLogout logout -> logout.sessionId();
                    default -> null;
                })
                .filter(Objects::nonNull)
                .distinct()
                .toList();
    }

    // Emits a USER_UPSERT ahead of the first SESSION_SYNC of its user (R-SPI-9).
    private List<SwitchyardPayload> read(RealmModel realm) {
        List<SwitchyardPayload> items = new ArrayList<>();
        Set<String> emittedUsers = new HashSet<>();
        for (Target target : targets.values()) {
            switch (target.kind()) {
                case USER -> addUser(realm, target.userId(), emittedUsers, items);
                case SESSION -> {
                    if (targets.containsKey("user:" + target.userId())) {
                        addUser(realm, target.userId(), emittedUsers, items);
                    }
                    UserSessionModel userSession = session.sessions().getUserSession(realm, target.sessionId());
                    if (userSession != null) {
                        items.add(SnapshotReader.session(userSession));
                    }
                }
                case LOGOUT -> items.add(new SessionLogout(target.sessionId(), target.userId()));
            }
        }
        return items;
    }

    private void addUser(RealmModel realm, String userId, Set<String> emittedUsers, List<SwitchyardPayload> items) {
        if (emittedUsers.add(userId)) {
            // R-SPI-24: a user without a local copy has nothing the target could store
            UserModel user = UserStoragePrivateUtil.userLocalStorage(session).getUserById(realm, userId);
            if (user != null) {
                items.add(SnapshotReader.user(session, realm, user));
            }
        }
    }

    private void release() {
        if (held != null) {
            held.release();
        }
        body = null;
    }

    private final class Prepare extends AbstractKeycloakTransaction {

        @Override
        protected void commitImpl() {
            prepare();
        }

        @Override
        protected void rollbackImpl() {
            release();
        }
    }

    private final class AfterCompletion extends AbstractKeycloakTransaction {

        @Override
        protected void commitImpl() {
            try {
                if (body != null) {
                    dispatcher.send(summary, body);
                }
            } finally {
                release();
            }
        }

        // The triggering transaction rolled back, or a prepare hook failed (R-SPI-11).
        @Override
        protected void rollbackImpl() {
            release();
        }
    }
}
