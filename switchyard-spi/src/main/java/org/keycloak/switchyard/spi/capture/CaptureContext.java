// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import org.jboss.logging.Logger;
import org.keycloak.Config;
import org.keycloak.common.Version;
import org.keycloak.events.Details;
import org.keycloak.events.Event;
import org.keycloak.events.EventType;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.events.admin.AuthDetails;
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
import org.keycloak.storage.StorageId;
import org.keycloak.storage.UserStoragePrivateUtil;
import org.keycloak.switchyard.common.BatchSummary;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.GrantRevoke;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SingleUseKeys;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.common.SingleUseRemove;
import org.keycloak.switchyard.common.StoredAdminEvent;
import org.keycloak.switchyard.common.StoredEvent;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.TokenRevoke;
import org.keycloak.switchyard.common.UserLogout;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.singleuse.ParKeys;
import org.keycloak.util.TokenUtil;

/**
 * The capture targets of one realm in one transaction, and the hooks that turn them into one batch (C-3, C-4).
 * {@code onEvent} only records targets; after the commit, the guard reads and sends them under the rows' locks (R-SPI-28).
 */
public final class CaptureContext {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Logger LOG = Logger.getLogger(CaptureContext.class);
    static final String CAPTURE_CHECK = "SWITCHYARD-CAPTURE-CHECK";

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
    // The state after the transaction's last write per single-use key (R-SPI-34); the keys can be bearer secrets (R-CFG-4).
    private final Map<String, SwitchyardPayload> singleUse = new LinkedHashMap<>();
    // D-52: the writes that Keycloak applies at once, which a rollback leaves in place
    private final Map<String, SwitchyardPayload> immediate = new LinkedHashMap<>();
    private final List<SwitchyardPayload> stored = new ArrayList<>();
    // D-117: the users that a wrapper captured, and the users that an old path captured, with the path
    private final Set<String> wrapped = new HashSet<>();
    private final Map<String, String> checked = new LinkedHashMap<>();

    private static final String REUSE_EXCEEDED = "Maximum allowed refresh token reuse exceeded";

    // D-44: a reuse error, tagged with the session of the event's own transaction
    private record Pending(KeycloakSession origin, Dispatcher dispatcher, String realmId, Target target) {
    }

    private static final ThreadLocal<List<Pending>> PENDING = new ThreadLocal<>();

    private CaptureContext(KeycloakSession session, Dispatcher dispatcher, String realmId) {
        this.session = session;
        this.dispatcher = dispatcher;
        this.realmId = realmId;
    }

    /**
     * Records the targets of a successful user event (R-SPI-1 … R-SPI-4, R-SPI-18, R-SPI-19); ignores other events.
     */
    public static void record(KeycloakSession session, Dispatcher dispatcher, Event event) {
        if (!dispatcher.recording()) {
            return;
        }
        if (event.getType() == EventType.REFRESH_TOKEN_ERROR) {
            reuseExceeded(session, dispatcher, event);
            return;
        }
        if (mirrored(session) || event.getError() != null || event.getType() == null || event.getUserId() == null
                || event.getRealmId() == null) {
            return;
        }
        if (USER_CHANGES.contains(event.getType())) {
            CaptureContext context = of(session, dispatcher, event.getRealmId()).captureUser(event.getUserId());
            if (!unchanged(event)) {
                context.check(event.getUserId(), "event " + event.getType());
            }
            return;
        }
        if (event.getType() == EventType.DELETE_ACCOUNT) {
            of(session, dispatcher, event.getRealmId()).captureDelete(event.getUserId()).check(event.getUserId(), "event " + event.getType());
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
            case CLIENT_LOGIN -> clientLogin(session, dispatcher, event);
            case REFRESH_TOKEN -> refresh(of(session, dispatcher, event.getRealmId()), event);
            case LOGOUT -> logout(session, dispatcher, event);
            default -> {
            }
        }
    }

    // R-SPI-51, R-SPI-52: Keycloak stores the service-account session only when it issues a refresh token for it (A-44)
    private static void clientLogin(KeycloakSession session, Dispatcher dispatcher, Event event) {
        if (event.getDetails() != null && event.getDetails().get(Details.REFRESH_TOKEN_TYPE) != null) {
            of(session, dispatcher, event.getRealmId()).captureSession(event, Kind.SESSION).captureOffline(event);
        }
    }

    // R-SPI-42: without the user cache, no invalidation reports changes without events, so each refresh also sends the user
    private static void refresh(CaptureContext context, Event event) {
        if (context.dispatcher.isUserCacheDisabled()) {
            context.captureUser(event.getUserId());
        }
        context.captureSession(event, Kind.SESSION).captureOffline(event);
    }

    /**
     * Sends, in a batch of their own per realm, the users whose cached copies the node invalidated and that no capture of the
     * session names (R-SPI-37); the realm of each comes from its stored row, or for a user without one from the event, which
     * then sends a {@code USER_DELETE}.
     */
    public static void invalidated(KeycloakSession session, Dispatcher dispatcher, Map<String, String> users) {
        if (!dispatcher.recording() || mirrored(session)) {
            return;
        }
        Set<String> named = new HashSet<>();
        session.getAttributes().values().forEach(value -> {
            if (value instanceof CaptureContext context) {
                context.targets.keySet().stream().filter(key -> key.startsWith("user:")).forEach(key -> named.add(key.substring("user:".length())));
            }
        });
        Map<String, String> unnamed = new LinkedHashMap<>(users);
        unnamed.keySet().removeAll(named);
        if (unnamed.isEmpty()) {
            return;
        }
        Map<String, CaptureContext> contexts = new LinkedHashMap<>();
        try {
            Map<String, String> stored = dispatcher.guard().realms(session, unnamed.keySet());
            unnamed.forEach((userId, eventRealmId) -> {
                String realmId = stored.get(userId);
                if (realmId != null) {
                    contexts.computeIfAbsent(realmId, id -> new CaptureContext(session, dispatcher, id)).captureUser(userId);
                } else if (eventRealmId != null) {
                    contexts.computeIfAbsent(eventRealmId, id -> new CaptureContext(session, dispatcher, id)).captureDelete(userId);
                }
            });
        } catch (RuntimeException e) {
            dispatcher.captureFailed("unknown", unnamed.keySet().toString(), e);
            return;
        }
        contexts.values().forEach(CaptureContext::sendAfterCommit);
    }

    // R-SPI-33: Keycloak detaches the client session for the error after this event, so the session is read once the request's session closes
    private static void reuseExceeded(KeycloakSession session, Dispatcher dispatcher, Event event) {
        Map<String, String> details = event.getDetails() == null ? Map.of() : event.getDetails();
        if (mirrored(session) || !REUSE_EXCEEDED.equals(details.get(Details.REASON)) || event.getSessionId() == null || event.getRealmId() == null) {
            return;
        }
        // The event names the user only after the check, so the refresh token's subject names it
        String userId = event.getUserId() != null ? event.getUserId() : details.get(Details.REFRESH_TOKEN_SUB);
        boolean offline = TokenUtil.TOKEN_TYPE_OFFLINE.equals(details.get(Details.REFRESH_TOKEN_TYPE));
        List<Pending> pending = PENDING.get();
        if (pending == null) {
            pending = new ArrayList<>();
            PENDING.set(pending);
        }
        pending.add(new Pending(session, dispatcher, event.getRealmId(), Target.session(Kind.SESSION, userId, event.getSessionId(), offline, true)));
    }

    /**
     * Sends, each in a batch of its own, the reuse errors that another session recorded on this thread (R-SPI-33, D-44); the
     * listener calls it when its session closes, after the transaction has ended.
     */
    public static void closed(KeycloakSession session) {
        List<Pending> pending = PENDING.get();
        if (pending == null) {
            return;
        }
        List<Pending> ready = pending.stream().filter(entry -> entry.origin() != session).toList();
        pending.removeAll(ready);
        if (pending.isEmpty()) {
            PENDING.remove();
        }
        for (Pending entry : ready) {
            CaptureContext context = new CaptureContext(session, entry.dispatcher(), entry.realmId());
            context.captureSession(entry.target());
            context.sendAfterCommit();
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
            // D-117: unchecked, because without a consent it removes only offline sessions, which the GRANT_REVOKE item carries;
            // a consent goes through the user provider's revokeConsentForClient
            of(session, dispatcher, event.getRealmId()).captureUser(event.getUserId()).captureGrantRevoke(event.getUserId(), details.get(Details.REVOKED_CLIENT));
        }
    }

    /**
     * Records the targets of a successful admin event on {@code users/{id}} or below, or on {@code sessions/{id}}
     * (R-SPI-17, R-SPI-19 … R-SPI-22).
     */
    public static void record(KeycloakSession session, Dispatcher dispatcher, AdminEvent event) {
        if (!dispatcher.recording() || mirrored(session) || event.getError() != null || event.getRealmId() == null || event.getOperationType() == null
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
        String path = "admin " + event.getOperationType() + " " + event.getResourceType() + " " + event.getResourcePath();
        if (userAction && event.getOperationType() == OperationType.DELETE && segments.length == 2) {
            context.captureDelete(userId).check(userId, path);
            return;
        }
        context.captureUser(userId);
        if (!unchanged(event, segments)) {
            context.check(userId, path);
        }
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
        if (!dispatcher.recording()) {
            return;
        }
        switch (event) {
            case GroupModel.GroupMemberJoinEvent e -> model(e.getKeycloakSession(), dispatcher, e.getRealm(), e.getUser(), Kind.USER, e);
            case GroupModel.GroupMemberLeaveEvent e -> model(e.getKeycloakSession(), dispatcher, e.getRealm(), e.getUser(), Kind.USER, e);
            case RoleModel.RoleGrantedEvent e -> model(e.getKeycloakSession(), dispatcher, e.getRealm(), e.getUser(), Kind.USER, e);
            case RoleModel.RoleRevokedEvent e -> model(e.getKeycloakSession(), dispatcher, e.getRealm(), e.getUser(), Kind.USER, e);
            case FederatedIdentityModel.FederatedIdentityCreatedEvent e -> model(e.getKeycloakSession(), dispatcher, e.getRealm(), e.getUser(), Kind.USER, e);
            case FederatedIdentityModel.FederatedIdentityRemovedEvent e -> model(e.getKeycloakSession(), dispatcher, e.getRealm(), e.getUser(), Kind.USER, e);
            case OrganizationModel.OrganizationMembershipEvent e ->
                    model(e.getSession(), dispatcher, e.getSession().getContext().getRealm(), e.getUser(), Kind.USER, e);
            // Removing a managed organization member publishes no UserRemovedEvent, only this one; see the plan's removals.
            case UserModel.UserPreRemovedEvent e -> model(e.getKeycloakSession(), dispatcher, e.getRealm(), e.getUser(), Kind.DELETE, e);
            default -> {
            }
        }
    }

    /**
     * Records the user of a write through the wrapped user provider that took effect, or its removal (R-SPI-46, R-SPI-56, D-89);
     * a write that names no realm takes the realm of the session's context.
     */
    public static void userWritten(KeycloakSession session, Dispatcher dispatcher, RealmModel realm, String userId, boolean removed) {
        if (dispatcher.recording()) {
            CaptureContext context = user(session, dispatcher, realm != null ? realm : session.getContext().getRealm(), userId,
                    removed ? Kind.DELETE : Kind.USER);
            if (context != null) {
                context.wrapped.add(userId);
            }
        }
    }

    private static void model(KeycloakSession session, Dispatcher dispatcher, RealmModel realm, UserModel user, Kind kind, ProviderEvent event) {
        String userId = user == null ? null : user.getId();
        CaptureContext context = user(session, dispatcher, realm, userId, kind);
        if (context != null) {
            context.check(userId, "model " + event.getClass().getSimpleName());
        }
    }

    private static CaptureContext user(KeycloakSession session, Dispatcher dispatcher, RealmModel realm, String userId, Kind kind) {
        // Model events also fire outside of requests, for example on a realm import at startup.
        if (session == null || realm == null || userId == null || mirrored(session) || !session.getTransactionManager().isActive()) {
            return null;
        }
        CaptureContext context = of(session, dispatcher, realm.getId());
        if (kind == Kind.DELETE) {
            context.captureDelete(userId);
        } else {
            context.captureUser(userId);
        }
        return context;
    }

    /** Records a single-use record written with {@code put}, which Keycloak stores at the commit (R-SPI-34). */
    public static void singleUsePut(KeycloakSession session, Dispatcher dispatcher, String key, long lifespanSeconds, Map<String, String> notes) {
        if (revoked(key)) {
            tokenRevoke(session, dispatcher, revokedId(key), lifespanSeconds, false);
            return;
        }
        singleUse(session, dispatcher, key, false,
                (wireKey, previous) -> new SingleUsePut(wireKey, System.currentTimeMillis() + lifespanSeconds * 1000, copy(notes)));
    }

    /** Records a single-use record written with {@code putIfAbsent}, without notes (R-SPI-34). */
    public static void singleUsePutIfAbsent(KeycloakSession session, Dispatcher dispatcher, String key, long lifespanSeconds) {
        if (revoked(key)) {
            tokenRevoke(session, dispatcher, revokedId(key), lifespanSeconds, true);
            return;
        }
        singleUse(session, dispatcher, key, true,
                (wireKey, previous) -> new SingleUsePut(wireKey, System.currentTimeMillis() + lifespanSeconds * 1000, null));
    }

    /** Records a single-use record written with {@code replace}, which keeps its lifespan (R-SPI-34, D-42). */
    public static void singleUseReplace(KeycloakSession session, Dispatcher dispatcher, String key, Map<String, String> notes) {
        if (revoked(key)) {
            return; // Keycloak never replaces or removes a revocation; it expires
        }
        // A record that this transaction stored is sent with its expiry time, as the target may not have it yet.
        singleUse(session, dispatcher, key, true, (wireKey, previous) -> new SingleUsePut(wireKey,
                previous instanceof SingleUsePut put ? put.expiresAt() : null, copy(notes)));
    }

    /** Records the removal of a single-use record (R-SPI-34). */
    public static void singleUseRemove(KeycloakSession session, Dispatcher dispatcher, String key) {
        if (revoked(key)) {
            return;
        }
        singleUse(session, dispatcher, key, true, (wireKey, previous) -> new SingleUseRemove(wireKey));
    }

    /**
     * Records a token that {@code RevokedTokenProvider} newly revoked (R-SPI-41); the provider of 26.8.2 without {@code stateless}
     * stores it in the single-use store too, which keeps one item per token ID (D-40).
     */
    public static void revokedToken(KeycloakSession session, Dispatcher dispatcher, String id, long lifespanSeconds) {
        tokenRevoke(session, dispatcher, id, lifespanSeconds, false);
    }

    private static void tokenRevoke(KeycloakSession session, Dispatcher dispatcher, String id, long lifespanSeconds, boolean atOnce) {
        if (!dispatcher.recording()) {
            return;
        }
        singleUse(session, dispatcher, id + SingleUseKeys.REVOKED_SUFFIX, atOnce,
                (key, previous) -> new TokenRevoke(id, System.currentTimeMillis() + lifespanSeconds * 1000));
    }

    private static boolean revoked(String key) {
        return key != null && key.endsWith(SingleUseKeys.REVOKED_SUFFIX);
    }

    private static String revokedId(String key) {
        return key.substring(0, key.length() - SingleUseKeys.REVOKED_SUFFIX.length());
    }

    // R-SPI-53: an event that the event store wrote in this transaction
    public static void eventStored(KeycloakSession session, Dispatcher dispatcher, Event event) {
        if (!storing(session, dispatcher, event.getRealmId()) || event.getType() == null) {
            return;
        }
        of(session, dispatcher, event.getRealmId()).stored.add(stored(event));
    }

    static StoredEvent stored(Event event) {
        return new StoredEvent(new StoredEvent.Event(event.getId(), event.getTime(), event.getType().name(), event.getRealmId(), event.getClientId(),
                event.getUserId(), event.getSessionId(), event.getIpAddress(), event.getError(), copy(event.getDetails())));
    }

    // R-SPI-53: an admin event that the event store wrote in this transaction, with the representation only if the store kept it
    public static void adminEventStored(KeycloakSession session, Dispatcher dispatcher, AdminEvent event, boolean includeRepresentation) {
        if (!storing(session, dispatcher, event.getRealmId()) || event.getOperationType() == null) {
            return;
        }
        of(session, dispatcher, event.getRealmId()).stored.add(stored(event, includeRepresentation));
    }

    static StoredAdminEvent stored(AdminEvent event, boolean includeRepresentation) {
        AuthDetails auth = event.getAuthDetails();
        return new StoredAdminEvent(new StoredAdminEvent.Event(event.getId(), event.getTime(), event.getRealmId(),
                auth == null ? null : new StoredAdminEvent.AuthDetails(auth.getRealmId(), auth.getClientId(), auth.getUserId(), auth.getIpAddress()),
                event.getOperationType().toString(), event.getResourceTypeAsString(), event.getResourcePath(),
                includeRepresentation ? event.getRepresentation() : null, event.getError(), copy(event.getDetails())));
    }

    private static boolean storing(KeycloakSession session, Dispatcher dispatcher, String realmId) {
        return dispatcher.recording() && realmId != null && !mirrored(session) && session.getTransactionManager().isActive();
    }

    // A-30, D-32: authorization codes and refresh locks matter only on the cluster that wrote them
    private static boolean skipped(String key) {
        return key.startsWith("code:") || key.startsWith("refreshLock:");
    }

    private static void singleUse(KeycloakSession session, Dispatcher dispatcher, String key, boolean atOnce,
            BiFunction<String, SwitchyardPayload, SwitchyardPayload> write) {
        if (!dispatcher.recording() || key == null || skipped(key) || mirrored(session) || !session.getTransactionManager().isActive()) {
            return;
        }
        String realmId = singleUseRealm(session);
        if (realmId == null) {
            return;
        }
        String wireKey = ParKeys.toWire(key, realmId);
        CaptureContext context = of(session, dispatcher, realmId);
        context.singleUse.put(wireKey, write.apply(wireKey, context.singleUse.get(wireKey)));
        if (atOnce) {
            context.immediate.put(wireKey, write.apply(wireKey, context.immediate.get(wireKey)));
        }
    }

    // D-43: both stores are global, so the realm only selects the apply endpoint
    private static String singleUseRealm(KeycloakSession session) {
        RealmModel realm = session.getContext().getRealm();
        if (realm == null) {
            realm = session.realms().getRealmByName(Config.getAdminRealm());
        }
        return realm == null ? null : realm.getId();
    }

    private static Map<String, String> copy(Map<String, String> notes) {
        // PAR records can carry notes without a value, which Map.copyOf rejects.
        return notes == null || notes.isEmpty() ? null : Collections.unmodifiableMap(new LinkedHashMap<>(notes));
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
            // D-62: creating the session provider enlists Keycloak's after-completion step that writes the sessions before this one
            session.sessions();
            session.getTransactionManager().enlistAfterCompletion(context.new AfterCompletion());
        }
        return context;
    }

    private CaptureContext captureUser(String userId) {
        targets.putIfAbsent("user:" + userId, Target.user(Kind.USER, userId));
        return this;
    }

    // R-SPI-19: the delete takes the user's place, and the user's other items are dropped when reading
    private CaptureContext captureDelete(String userId) {
        deletedUsers.add(userId);
        targets.put("user:" + userId, Target.user(Kind.DELETE, userId));
        return this;
    }

    private CaptureContext check(String userId, String path) {
        checked.putIfAbsent(userId, path);
        return this;
    }

    // D-117: a password of a user without import that its provider stores, for example in an LDAP directory, changes no local data
    private static boolean unchanged(Event event) {
        return (event.getType() == EventType.UPDATE_PASSWORD || event.getType() == EventType.RESET_PASSWORD
                || event.getType() == EventType.UPDATE_CREDENTIAL)
                && !StorageId.isLocalStorage(event.getUserId());
    }

    // D-117: admin actions that change no user data, so no wrapper captures them
    private static boolean unchanged(AdminEvent event, String[] segments) {
        if (event.getOperationType() != OperationType.ACTION || event.getResourceType() != ResourceType.USER || segments.length < 3) {
            return false;
        }
        return switch (segments[2]) {
            // they send an email with an action token; the user's change comes later, through the token
            case "send-verify-email", "execute-actions-email", "reset-password-email" -> true;
            // it creates a session for the administrator in the user's name and leaves the user as it is
            case "impersonation" -> true;
            default -> false;
        };
    }

    // D-117: one ERROR line per user that an old path captured and no wrapper did, which the end-to-end tests look for
    private void reportUnwrapped() {
        if (!dispatcher.config().captureCheck()) {
            return;
        }
        checked.forEach((userId, path) -> {
            if (!wrapped.contains(userId)) {
                LOG.errorf("%s %s captured user %s, which no wrapper captured in the same transaction", CAPTURE_CHECK, path, userId);
            }
        });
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

    // R-SPI-28 … R-SPI-31, R-SPI-43; R-TRC-1: one span for the capture and dispatch of the batch
    private void sendAfterCommit() {
        Span span = Tracing.startDispatch(session);
        try (Scope ignored = span.makeCurrent()) {
            guardAndSend();
        } finally {
            span.end();
        }
    }

    private void guardAndSend() {
        reportUnwrapped();
        long deadline = System.nanoTime() + dispatcher.config().dispatchTimeout().toNanos();
        // A removed session without a stored row has no user (R-SPI-21).
        Set<String> users = new HashSet<>();
        Set<String> sessions = new HashSet<>();
        for (Target target : targets.values()) {
            if (target.userId() != null) {
                users.add(target.userId());
            }
            if (target.sessionId() != null) {
                sessions.add(target.sessionId());
            }
        }
        Guard guard = dispatcher.guard();
        try {
            if (users.isEmpty() && sessions.isEmpty()) {
                // R-SPI-43: only single-use records and stored events, which name no user or session
                guard.unguarded(session, realmId, (guarded, realm, rows) -> send(guarded, realm, null, Mode.GUARDED));
            } else if (!guard.run(session, realmId, users, sessions, deadline,
                    (guarded, realm, rows) -> send(guarded, realm, rows, rows.isEmpty() ? Mode.WITHOUT_ROWS : Mode.GUARDED))) {
                guard.unguarded(session, realmId, (guarded, realm, rows) -> send(guarded, realm, null, Mode.TIMED_OUT));
            }
        } catch (RuntimeException e) {
            Tracing.outcome(Span.current(), "capture_failed");
            dispatcher.captureFailed(realmId, targets.keySet().toString(), e);
        }
    }

    private enum Mode { GUARDED, WITHOUT_ROWS, TIMED_OUT }

    // Without rows, nothing is locked, so the session reads fall back to the session provider.
    private void send(KeycloakSession guarded, RealmModel realm, Guard.Rows rows, Mode mode) {
        try {
            Span span = Span.current();
            List<SwitchyardPayload> items = read(guarded, realm, mode == Mode.GUARDED ? rows : null);
            if (items.isEmpty()) {
                Tracing.outcome(span, "empty");
                return;
            }
            UUID batchId = UUID.randomUUID();
            byte[] body = MAPPER.writeValueAsBytes(batch(batchId, dispatcher, realm, items, null, mode != Mode.GUARDED));
            BatchSummary summary = BatchSummary.of(batchId, realm.getName(), items);
            ClusterName source = dispatcher.config().cluster();
            Tracing.describe(span, batchId, realm.getName(), source, source.peer(), Version.VERSION, items, mode == Mode.GUARDED);
            switch (mode) {
                case WITHOUT_ROWS -> {
                    span.addEvent("switchyard.guard.without_rows");
                    dispatcher.sentWithoutRows(summary);
                }
                case TIMED_OUT -> {
                    span.addEvent("switchyard.guard.timed_out");
                    dispatcher.guardTimedOut(summary);
                }
                case GUARDED -> {
                }
            }
            Tracing.outcome(span, dispatcher.send(summary, body));
        } catch (RuntimeException | JsonProcessingException e) {
            Tracing.outcome(Span.current(), "capture_failed");
            dispatcher.captureFailed(realm.getName(), targets.keySet().toString(),
                    e instanceof RuntimeException r ? r : new IllegalStateException(e));
        }
    }

    static SwitchyardBatch batch(UUID batchId, Dispatcher dispatcher, RealmModel realm, List<SwitchyardPayload> items, Boolean resync,
            boolean unguarded) {
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, batchId, dispatcher.config().cluster(), Version.VERSION, realm.getName(),
                System.currentTimeMillis(), userIds(items), sessionIds(items), singleUseKeys(items), items, resync, unguarded ? Boolean.TRUE : null);
    }

    // CA-9: the proxy orders by the key's hash, which does not reveal the key
    private static List<String> singleUseKeys(List<SwitchyardPayload> items) {
        List<String> hashes = items.stream()
                .map(item -> switch (item) {
                    case SingleUsePut put -> SingleUseKeys.hash(put.key());
                    case SingleUseRemove remove -> SingleUseKeys.hash(remove.key());
                    case TokenRevoke revoke -> SingleUseKeys.revokedTokenHash(revoke.tokenId());
                    default -> null;
                })
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        return hashes.isEmpty() ? null : hashes;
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
    // R-SPI-32: under the lock, a session without a row is gone
    private List<SwitchyardPayload> read(KeycloakSession session, RealmModel realm, Guard.Rows rows) {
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
                    UserSessionModel userSession = rows != null && !rows.session(target.sessionId(), target.offline()) ? null
                            : target.offline()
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
        items.addAll(singleUse.values());
        items.addAll(stored);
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

    // D-112: the rows in the guard's transaction choose the item; R-SPI-24: a user without local data gets none
    private void addUser(KeycloakSession session, RealmModel realm, String userId, Set<String> emittedUsers, List<SwitchyardPayload> items) {
        if (emittedUsers.add(userId)) {
            UserModel user = UserStoragePrivateUtil.userLocalStorage(session).getUserById(realm, userId);
            if (user != null) {
                items.add(SnapshotReader.user(session, realm, user));
            } else if (!StorageId.isLocalStorage(userId) && dispatcher.guard().federatedUser(session, realm.getId(), userId)) {
                items.add(SnapshotReader.federatedUser(session, realm, userId));
            }
        }
    }

    private final class AfterCompletion extends AbstractKeycloakTransaction {

        @Override
        protected void commitImpl() {
            sendAfterCommit();
        }

        // The triggering transaction rolled back (R-SPI-11); the writes that Keycloak applied at once remain (R-SPI-44).
        @Override
        protected void rollbackImpl() {
            targets.clear();
            stored.clear();
            singleUse.clear();
            singleUse.putAll(immediate);
            if (!singleUse.isEmpty()) {
                sendAfterCommit();
            }
        }
    }
}
