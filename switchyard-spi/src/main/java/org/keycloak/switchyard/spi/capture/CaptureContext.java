// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.util.ArrayList;
import java.util.EnumSet;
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
import org.keycloak.events.Details;
import org.keycloak.events.Event;
import org.keycloak.events.EventType;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.events.admin.OperationType;
import org.keycloak.events.admin.ResourceType;
import org.keycloak.models.AbstractKeycloakTransaction;
import org.keycloak.models.FederatedIdentityModel;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.OrganizationModel;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RoleModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.provider.ProviderEvent;
import org.keycloak.storage.UserStoragePrivateUtil;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.UserLocks;
import org.keycloak.util.TokenUtil;

/**
 * The capture targets of one realm in one transaction, and the hooks that turn them into one batch (C-3, C-4).
 * {@code onEvent} only records targets; the prepare hook reads and serializes, the after-completion hook sends.
 */
public final class CaptureContext {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private enum Kind { USER, SESSION, OFFLINE_SESSION, LOGOUT, DELETE }

    // R-SPI-18
    private static final Set<EventType> USER_CHANGES = EnumSet.of(EventType.REGISTER, EventType.UPDATE_PROFILE, EventType.UPDATE_EMAIL,
            EventType.VERIFY_EMAIL, EventType.VERIFY_PROFILE, EventType.UPDATE_PASSWORD, EventType.UPDATE_TOTP, EventType.REMOVE_TOTP,
            EventType.UPDATE_CREDENTIAL, EventType.REMOVE_CREDENTIAL, EventType.RESET_PASSWORD, EventType.FEDERATED_IDENTITY_LINK,
            EventType.REMOVE_FEDERATED_IDENTITY, EventType.FEDERATED_IDENTITY_OVERRIDE_LINK, EventType.IDENTITY_PROVIDER_LINK_ACCOUNT,
            EventType.GRANT_CONSENT, EventType.UPDATE_CONSENT, EventType.CUSTOM_REQUIRED_ACTION, EventType.EXECUTE_ACTION_TOKEN,
            EventType.USER_DISABLED_BY_PERMANENT_LOCKOUT);

    // R-SPI-17: admin events on a user and below; paths of groups or roles are ignored
    private static final Set<ResourceType> USER_RESOURCES = EnumSet.of(ResourceType.USER, ResourceType.GROUP_MEMBERSHIP,
            ResourceType.REALM_ROLE_MAPPING, ResourceType.CLIENT_ROLE_MAPPING);

    private record Target(Kind kind, String userId, String sessionId) {
    }

    private final KeycloakSession session;
    private final Dispatcher dispatcher;
    private final String realmId;
    // Keyed by entity, so a later capture keeps the position of the first one (R-SPI-9).
    private final Map<String, Target> targets = new LinkedHashMap<>();
    private final Set<String> deletedUsers = new HashSet<>();
    private UserLocks.Held held;
    private BatchSummary summary;
    private byte[] body;

    private CaptureContext(KeycloakSession session, Dispatcher dispatcher, String realmId) {
        this.session = session;
        this.dispatcher = dispatcher;
        this.realmId = realmId;
    }

    /**
     * Records the targets of a successful user event (R-SPI-1 … R-SPI-4, R-SPI-18, R-SPI-19); ignores other events.
     */
    public static void record(KeycloakSession session, Dispatcher dispatcher, Event event) {
        if (mirrored(session) || event.getError() != null || event.getType() == null || event.getUserId() == null
                || event.getRealmId() == null) {
            return;
        }
        if (USER_CHANGES.contains(event.getType())) {
            of(session, dispatcher, event.getRealmId()).captureUser(event.getUserId());
            return;
        }
        if (event.getType() == EventType.DELETE_ACCOUNT) {
            of(session, dispatcher, event.getRealmId()).captureDelete(event.getUserId());
            return;
        }
        if (event.getSessionId() == null) {
            return;
        }
        switch (event.getType()) {
            case LOGIN -> of(session, dispatcher, event.getRealmId()).captureUser(event.getUserId()).captureSession(event, Kind.SESSION);
            case CODE_TO_TOKEN -> of(session, dispatcher, event.getRealmId()).captureUser(event.getUserId()).captureSession(event, Kind.SESSION)
                    .captureOffline(event);
            case REFRESH_TOKEN -> of(session, dispatcher, event.getRealmId()).captureSession(event, Kind.SESSION).captureOffline(event);
            case LOGOUT -> of(session, dispatcher, event.getRealmId()).captureSession(event, Kind.LOGOUT);
            default -> {
            }
        }
    }

    /**
     * Records the user of a successful admin event on {@code users/{id}} or below (R-SPI-17, R-SPI-19).
     */
    public static void record(KeycloakSession session, Dispatcher dispatcher, AdminEvent event) {
        if (mirrored(session) || event.getError() != null || event.getRealmId() == null || event.getOperationType() == null
                || !USER_RESOURCES.contains(event.getResourceType()) || event.getResourcePath() == null) {
            return;
        }
        String[] segments = event.getResourcePath().split("/");
        if (segments.length < 2 || !segments[0].equals("users") || segments[1].isEmpty()) {
            return;
        }
        CaptureContext context = of(session, dispatcher, event.getRealmId());
        if (event.getResourceType() == ResourceType.USER && event.getOperationType() == OperationType.DELETE && segments.length == 2) {
            context.captureDelete(segments[1]);
        } else {
            context.captureUser(segments[1]);
        }
    }

    /**
     * Records the user of a model event (R-SPI-17, R-SPI-19, D-20); ignores other events.
     */
    public static void record(Dispatcher dispatcher, ProviderEvent event) {
        switch (event) {
            case GroupModel.GroupMemberJoinEvent e -> user(e.getKeycloakSession(), dispatcher, e.getRealm(), e.getUser(), Kind.USER);
            case GroupModel.GroupMemberLeaveEvent e -> user(e.getKeycloakSession(), dispatcher, e.getRealm(), e.getUser(), Kind.USER);
            case RoleModel.RoleGrantedEvent e -> user(e.getKeycloakSession(), dispatcher, e.getRealm(), e.getUser(), Kind.USER);
            case RoleModel.RoleRevokedEvent e -> user(e.getKeycloakSession(), dispatcher, e.getRealm(), e.getUser(), Kind.USER);
            case FederatedIdentityModel.FederatedIdentityCreatedEvent e -> user(e.getKeycloakSession(), dispatcher, e.getRealm(), e.getUser(), Kind.USER);
            case FederatedIdentityModel.FederatedIdentityRemovedEvent e -> user(e.getKeycloakSession(), dispatcher, e.getRealm(), e.getUser(), Kind.USER);
            case OrganizationModel.OrganizationMembershipEvent e ->
                    user(e.getSession(), dispatcher, e.getSession().getContext().getRealm(), e.getUser(), Kind.USER);
            // Removing a managed organization member publishes no UserRemovedEvent, only this one; see the plan's removals.
            case UserModel.UserPreRemovedEvent e -> user(e.getKeycloakSession(), dispatcher, e.getRealm(), e.getUser(), Kind.DELETE);
            default -> {
            }
        }
    }

    private static void user(KeycloakSession session, Dispatcher dispatcher, RealmModel realm, UserModel user, Kind kind) {
        // Model events also fire outside of requests, for example on a realm import at startup.
        if (session == null || realm == null || user == null || mirrored(session) || !session.getTransactionManager().isActive()) {
            return;
        }
        CaptureContext context = of(session, dispatcher, realm.getId());
        if (kind == Kind.DELETE) {
            context.captureDelete(user.getId());
        } else {
            context.captureUser(user.getId());
        }
    }

    private static boolean mirrored(KeycloakSession session) {
        return session.getAttribute(Switchyard.MIRROR_INBOUND_APPLY) != null;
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

    // R-SPI-19: the delete takes the user's place, and the user's other items are dropped when reading
    private void captureDelete(String userId) {
        deletedUsers.add(userId);
        targets.put("user:" + userId, new Target(Kind.DELETE, userId, null));
    }

    private CaptureContext captureSession(Event event, Kind kind) {
        targets.put("session:" + event.getSessionId(), new Target(kind, event.getUserId(), event.getSessionId()));
        return this;
    }

    // R-SPI-23: the token endpoint names the type of the refresh token it issued
    private CaptureContext captureOffline(Event event) {
        if (event.getDetails() != null && TokenUtil.TOKEN_TYPE_OFFLINE.equals(event.getDetails().get(Details.REFRESH_TOKEN_TYPE))) {
            targets.put("offline:" + event.getSessionId(), new Target(Kind.OFFLINE_SESSION, event.getUserId(), event.getSessionId()));
        }
        return this;
    }

    private void prepare() {
        Set<String> userIds = new LinkedHashSet<>();
        targets.values().forEach(target -> userIds.add(target.userId()));
        held = dispatcher.locks().acquire(userIds, dispatcher.config().dispatchTimeout());
        RealmModel realm = session.realms().getRealm(realmId);
        if (realm == null) {
            release();
            return;
        }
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
            dispatcher.captureFailed(realm.getName(), targets.keySet().toString(),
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
            if (target.kind() != Kind.DELETE && deletedUsers.contains(target.userId())) {
                continue;
            }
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
                case OFFLINE_SESSION -> {
                    UserSessionModel userSession = session.sessions().getOfflineUserSession(realm, target.sessionId());
                    if (userSession != null) {
                        items.add(SnapshotReader.session(userSession));
                    }
                }
                case LOGOUT -> items.add(new SessionLogout(target.sessionId(), target.userId()));
                case DELETE -> items.add(new UserDelete(target.userId()));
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
