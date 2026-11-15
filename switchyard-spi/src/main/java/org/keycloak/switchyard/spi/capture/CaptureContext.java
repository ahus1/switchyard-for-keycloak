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
import org.keycloak.models.ClientModel;
import org.keycloak.models.FederatedIdentityModel;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.OrganizationModel;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RoleModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.models.session.UserSessionPersisterProvider;
import org.keycloak.provider.ProviderEvent;
import org.keycloak.storage.UserStoragePrivateUtil;
import org.keycloak.switchyard.common.BatchSummary;
import org.keycloak.switchyard.common.GrantRevoke;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserLogout;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.UserLocks;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.connections.jpa.util.JpaUtils;
import org.keycloak.models.utils.KeycloakModelUtils;
import jakarta.persistence.EntityManager;
import org.keycloak.util.TokenUtil;

/**
 * The capture targets of one realm in one transaction, and the hooks that turn them into one batch (C-3, C-4).
 * {@code onEvent} only records targets; the prepare hook reads and serializes, the after-completion hook sends.
 */
public final class CaptureContext {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    // R-SPK-5: the candidate guard's prototype, never enabled outside the spike
    private static final boolean GUARD = Boolean.getBoolean("switchyard.spike.guard");

    private enum Kind { USER, SESSION, LOGOUT, DELETE, USER_LOGOUT, GRANT_REVOKE }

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

    // A SESSION target with orLogout becomes a SESSION_LOGOUT when the session is absent (R-SPI-26).
    private record Target(Kind kind, String userId, String sessionId, boolean offline, boolean orLogout, String clientId) {

        static Target user(Kind kind, String userId) {
            return new Target(kind, userId, null, false, false, null);
        }

        static Target session(Kind kind, String userId, String sessionId, boolean offline, boolean orLogout) {
            return new Target(kind, userId, sessionId, offline, orLogout, null);
        }
    }

    private final KeycloakSession session;
    private final Dispatcher dispatcher;
    private final String realmId;
    // Keyed by entity, so a later capture keeps the position of the first one (R-SPI-9).
    private final Map<String, Target> targets = new LinkedHashMap<>();
    private final Set<String> deletedUsers = new HashSet<>();
    private UserLocks.Held held;
    private List<String> guardedUsers;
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
        if (event.getType() == EventType.REVOKE_GRANT) {
            revokeGrant(session, dispatcher, event);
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
            case LOGOUT -> logout(session, dispatcher, event);
            default -> {
            }
        }
    }

    // R-SPI-27: ending an application's sessions emits LOGOUT per online or offline session, also when it only detached the client
    private static void logout(KeycloakSession session, Dispatcher dispatcher, Event event) {
        CaptureContext context = of(session, dispatcher, event.getRealmId());
        if (event.getDetails() != null && event.getDetails().get(Details.REVOKED_CLIENT) != null) {
            context.captureSession(Target.session(Kind.SESSION, event.getUserId(), event.getSessionId(), false, true));
            context.captureSession(Target.session(Kind.SESSION, event.getUserId(), event.getSessionId(), true, true));
        } else {
            context.captureSession(event, Kind.LOGOUT);
        }
    }

    // R-SPI-22 for a revoked grant, which names the client; R-SPI-26 for a revoked refresh token, which also names its ID
    private static void revokeGrant(KeycloakSession session, Dispatcher dispatcher, Event event) {
        Map<String, String> details = event.getDetails() == null ? Map.of() : event.getDetails();
        if (details.get(Details.REFRESH_TOKEN_ID) != null) {
            if (event.getSessionId() != null) {
                CaptureContext context = of(session, dispatcher, event.getRealmId());
                context.captureSession(Target.session(Kind.SESSION, event.getUserId(), event.getSessionId(), false, true));
                context.captureSession(Target.session(Kind.SESSION, event.getUserId(), event.getSessionId(), true, true));
            }
        } else if (details.get(Details.REVOKED_CLIENT) != null) {
            of(session, dispatcher, event.getRealmId()).captureUser(event.getUserId()).captureGrantRevoke(event.getUserId(), details.get(Details.REVOKED_CLIENT));
        }
    }

    /**
     * Records the targets of a successful admin event on {@code users/{id}} or below, or on {@code sessions/{id}}
     * (R-SPI-17, R-SPI-19 … R-SPI-22).
     */
    public static void record(KeycloakSession session, Dispatcher dispatcher, AdminEvent event) {
        if (mirrored(session) || event.getError() != null || event.getRealmId() == null || event.getOperationType() == null
                || event.getResourcePath() == null) {
            return;
        }
        String[] segments = event.getResourcePath().split("/");
        if (segments.length < 2 || segments[1].isEmpty()) {
            return;
        }
        if (event.getResourceType() == ResourceType.USER_SESSION && event.getOperationType() == OperationType.DELETE && segments.length == 2
                && segments[0].equals("sessions")) {
            removeSession(session, dispatcher, event, segments[1]);
            return;
        }
        if (!USER_RESOURCES.contains(event.getResourceType()) || !segments[0].equals("users")) {
            return;
        }
        String userId = segments[1];
        CaptureContext context = of(session, dispatcher, event.getRealmId());
        boolean userAction = event.getResourceType() == ResourceType.USER;
        if (userAction && event.getOperationType() == OperationType.DELETE && segments.length == 2) {
            context.captureDelete(userId);
            return;
        }
        context.captureUser(userId);
        if (userAction && event.getOperationType() == OperationType.ACTION) {
            if (segments.length == 3 && segments[2].equals("logout")) {
                context.targets.putIfAbsent("logout:" + userId, Target.user(Kind.USER_LOGOUT, userId));
            } else if (segments.length == 4 && segments[2].equals("consents")) {
                context.captureGrantRevoke(userId, segments[3]);
            }
        }
    }

    // D-21: the admin event names only the session; its stored row still names the user until the commit (A-20)
    private static void removeSession(KeycloakSession session, Dispatcher dispatcher, AdminEvent event, String sessionId) {
        boolean offline = offline(event.getRepresentation());
        RealmModel realm = session.realms().getRealm(event.getRealmId());
        UserSessionPersisterProvider persister = session.getProvider(UserSessionPersisterProvider.class);
        UserSessionModel stored = realm == null || persister == null ? null : persister.loadUserSession(realm, sessionId, offline);
        String userId = stored == null || stored.getUser() == null ? null : stored.getUser().getId();
        of(session, dispatcher, event.getRealmId()).captureSession(Target.session(Kind.LOGOUT, userId, sessionId, offline, false));
    }

    private static boolean offline(String representation) {
        if (representation == null) {
            return false;
        }
        try {
            return MAPPER.readTree(representation).path("offline").asBoolean(false);
        } catch (JsonProcessingException e) {
            return false;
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
        targets.putIfAbsent("user:" + userId, Target.user(Kind.USER, userId));
        return this;
    }

    // R-SPI-19: the delete takes the user's place, and the user's other items are dropped when reading
    private void captureDelete(String userId) {
        deletedUsers.add(userId);
        targets.put("user:" + userId, Target.user(Kind.DELETE, userId));
    }

    private CaptureContext captureSession(Event event, Kind kind) {
        return captureSession(Target.session(kind, event.getUserId(), event.getSessionId(), false, false));
    }

    // One target per session form, so a later capture replaces an earlier one of the same form.
    private CaptureContext captureSession(Target target) {
        targets.put((target.offline() ? "offline:" : "session:") + target.sessionId(), target);
        return this;
    }

    // R-SPI-23: the token endpoint names the type of the refresh token it issued.
    // Keycloak removes the online session when the login was made for the first offline access (A-23).
    private CaptureContext captureOffline(Event event) {
        if (event.getDetails() != null && TokenUtil.TOKEN_TYPE_OFFLINE.equals(event.getDetails().get(Details.REFRESH_TOKEN_TYPE))) {
            captureSession(Target.session(Kind.SESSION, event.getUserId(), event.getSessionId(), false, true));
            captureSession(Target.session(Kind.SESSION, event.getUserId(), event.getSessionId(), true, false));
        }
        return this;
    }

    private void captureGrantRevoke(String userId, String clientId) {
        targets.putIfAbsent("grant:" + userId + ":" + clientId, new Target(Kind.GRANT_REVOKE, userId, null, false, false, clientId));
    }

    private void prepare() {
        Set<String> userIds = new LinkedHashSet<>();
        // A removed session without a stored row has no user (R-SPI-21).
        targets.values().stream().map(Target::userId).filter(Objects::nonNull).forEach(userIds::add);
        held = dispatcher.locks().acquire(userIds, dispatcher.config().dispatchTimeout());
        RealmModel realm = session.realms().getRealm(realmId);
        if (realm == null) {
            release();
            return;
        }
        if (GUARD) {
            guardedUsers = userIds.stream().sorted().toList();
            return;
        }
        try {
            List<SwitchyardPayload> items = read(session, realm);
            if (items.isEmpty()) {
                release();
                return;
            }
            UUID batchId = UUID.randomUUID();
            body = MAPPER.writeValueAsBytes(batch(batchId, dispatcher, realm, items, null));
            summary = BatchSummary.of(batchId, realm.getName(), items);
        } catch (RuntimeException | JsonProcessingException e) {
            release();
            dispatcher.captureFailed(realm.getName(), targets.keySet().toString(),
                    e instanceof RuntimeException r ? r : new IllegalStateException(e));
        }
    }

    static SwitchyardBatch batch(UUID batchId, Dispatcher dispatcher, RealmModel realm, List<SwitchyardPayload> items, Boolean resync) {
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, batchId, dispatcher.config().cluster(), realm.getName(),
                System.currentTimeMillis(), userIds(items), sessionIds(items), items, resync);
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
    private List<SwitchyardPayload> read(KeycloakSession session, RealmModel realm) {
        List<SwitchyardPayload> items = new ArrayList<>();
        Set<String> emittedUsers = new HashSet<>();
        for (Target target : targets.values()) {
            if (target.kind() != Kind.DELETE && deletedUsers.contains(target.userId())) {
                continue;
            }
            switch (target.kind()) {
                case USER -> addUser(session, realm, target.userId(), emittedUsers, items);
                case SESSION -> {
                    if (targets.containsKey("user:" + target.userId())) {
                        addUser(session, realm, target.userId(), emittedUsers, items);
                    }
                    UserSessionModel userSession = target.offline()
                            ? session.sessions().getOfflineUserSession(realm, target.sessionId())
                            : session.sessions().getUserSession(realm, target.sessionId());
                    if (userSession != null) {
                        items.add(SnapshotReader.session(userSession));
                    } else if (target.orLogout()) {
                        items.add(logout(target));
                    }
                }
                case LOGOUT -> items.add(logout(target));
                case DELETE -> items.add(new UserDelete(target.userId()));
                case USER_LOGOUT -> items.add(new UserLogout(target.userId()));
                case GRANT_REVOKE -> items.add(new GrantRevoke(target.userId(), target.clientId(), online(session, realm, target)));
            }
        }
        return items;
    }

    private static SessionLogout logout(Target target) {
        return new SessionLogout(target.sessionId(), target.userId(), target.offline() ? Boolean.TRUE : null);
    }

    // R-SPI-22: the source detached the client's online client sessions only if it revoked a consent
    private static Boolean online(KeycloakSession session, RealmModel realm, Target target) {
        ClientModel client = realm.getClientByClientId(target.clientId());
        UserModel user = session.users().getUserById(realm, target.userId());
        if (client == null || user == null) {
            return null;
        }
        boolean attached = session.sessions().getUserSessionsStream(realm, user)
                .anyMatch(userSession -> userSession.getAuthenticatedClientSessionByClient(client.getId()) != null);
        return attached ? null : Boolean.TRUE;
    }

    private static void addUser(KeycloakSession session, RealmModel realm, String userId, Set<String> emittedUsers, List<SwitchyardPayload> items) {
        if (emittedUsers.add(userId)) {
            // R-SPI-24: a user without a local copy has nothing the target could store
            UserModel user = UserStoragePrivateUtil.userLocalStorage(session).getUserById(realm, userId);
            if (user != null) {
                items.add(SnapshotReader.user(session, realm, user));
            }
        }
    }

    /**
     * The guard's prototype (R-SPK-5): after the commit, a new transaction locks the rows of the batch's users that exist,
     * reads the snapshot under the lock and sends it before it commits, so the batches of one user leave the cluster one at
     * a time, and each reads the state its predecessors' commits left.
     */
    private void sendGuarded() {
        KeycloakModelUtils.runJobInTransaction(session.getKeycloakSessionFactory(), guarded -> {
            EntityManager em = guarded.getProvider(JpaConnectionProvider.class).getEntityManager();
            if (!guardedUsers.isEmpty()) {
                em.createNativeQuery("SELECT ID FROM " + JpaUtils.getTableNameForNativeQuery("USER_ENTITY", em)
                                + " WHERE ID IN (:ids) ORDER BY ID FOR UPDATE")
                        .setParameter("ids", guardedUsers)
                        .getResultList();
            }
            RealmModel realm = guarded.realms().getRealm(realmId);
            if (realm == null) {
                return;
            }
            guarded.getContext().setRealm(realm);
            try {
                List<SwitchyardPayload> items = read(guarded, realm);
                if (!items.isEmpty()) {
                    UUID batchId = UUID.randomUUID();
                    dispatcher.send(BatchSummary.of(batchId, realm.getName(), items),
                            MAPPER.writeValueAsBytes(batch(batchId, dispatcher, realm, items, null)));
                }
            } catch (RuntimeException | JsonProcessingException e) {
                dispatcher.captureFailed(realm.getName(), targets.keySet().toString(),
                        e instanceof RuntimeException r ? r : new IllegalStateException(e));
            }
        });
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
                if (guardedUsers != null) {
                    sendGuarded();
                } else if (body != null) {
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
