// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import org.jboss.logging.Logger;
import org.keycloak.common.Version;
import org.keycloak.common.util.Time;
import org.keycloak.events.EventStoreProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.storage.StorageId;
import org.keycloak.storage.UserStoragePrivateUtil;
import org.keycloak.switchyard.common.BatchSummary;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.FederatedUserUpsert;
import org.keycloak.switchyard.common.ResyncRequest;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.StoredEventRef;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.TokenRevoke;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserSessions;
import org.keycloak.switchyard.common.UserUpsert;
import org.keycloak.switchyard.spi.ItemCipher;
import org.keycloak.switchyard.spi.events.StoredEvents;
import org.keycloak.switchyard.spi.singleuse.RevokedTokens;
import org.keycloak.switchyard.spi.user.DetachedFederatedUser;

/**
 * Reads the current state of the users, sessions, revoked tokens and stored events that a resync names: an administrator's resync records it in
 * the outbox (R-RSY-1, R-RSY-2, D-383), and the controller's resync of parked keys sends it as a batch with the {@code resync} flag (R-RSY-7).
 */
public final class Resync {

    private static final String NOTHING = "the request names no users, sessions, revoked tokens or stored events";

    private static final Logger LOG = Logger.getLogger(Resync.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** The response for the administrator: the proxy's, or the SPI's own when there is none. */
    public record Outcome(int status, String contentType, String body) {
    }

    private Resync() {
    }

    /**
     * Returns why the request cannot be served, or {@code null} if it can (R-RSY-4).
     */
    /** The number of users, sessions, revoked tokens and stored events that the request names. */
    public static int entries(ResyncRequest request) {
        if (request == null) {
            return 0;
        }
        return (request.users() == null ? 0 : request.users().size()) + (request.sessions() == null ? 0 : request.sessions().size())
                + tokens(request).size() + events(request).size() + adminEvents(request).size();
    }

    public static String validate(ResyncRequest request, int maxEntries) {
        if (request == null) {
            return NOTHING;
        }
        List<String> users = request.users() == null ? List.of() : request.users();
        List<ResyncRequest.Session> sessions = request.sessions() == null ? List.of() : request.sessions();
        List<ResyncRequest.RevokedToken> tokens = tokens(request);
        List<StoredEventRef> events = events(request);
        List<StoredEventRef> adminEvents = adminEvents(request);
        int entries = entries(request);
        if (entries == 0) {
            return NOTHING;
        }
        if (entries > maxEntries) {
            return "the request names " + entries + " entries, more than the maximum of " + maxEntries;
        }
        if (users.stream().anyMatch(Resync::blank) || sessions.stream().anyMatch(s -> s == null || blank(s.id()))) {
            return "the request names a user or session without an ID";
        }
        if (tokens.stream().anyMatch(t -> t == null || blank(t.id()) || t.expiresAt() == null)) {
            return "the request names a revoked token without an ID or expiry time";
        }
        if (Stream.concat(events.stream(), adminEvents.stream()).anyMatch(e -> e == null || blank(e.id()) || e.time() <= 0)) {
            return "the request names a stored event without an ID or time";
        }
        return null;
    }

    private static List<StoredEventRef> events(ResyncRequest request) {
        return request.events() == null ? List.of() : request.events();
    }

    private static List<StoredEventRef> adminEvents(ResyncRequest request) {
        return request.adminEvents() == null ? List.of() : request.adminEvents();
    }

    private static List<ResyncRequest.RevokedToken> tokens(ResyncRequest request) {
        return request.revokedTokens() == null ? List.of() : request.revokedTokens();
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    /** Where a resync records its items: users and sessions as snapshots that the send reads again, the other items sealed as read (R-RSY-1). */
    public interface Recorder {
        void user(String realmId, String userId);

        void session(String realmId, String userId, String sessionId, boolean offline);

        void sealed(String realmId, SwitchyardPayload payload);
    }

    /** Records through the writer capture in the transaction of {@code session}. */
    public static Recorder recorder(KeycloakSession session, WriterCapture writer) {
        return new Recorder() {
            @Override
            public void user(String realmId, String userId) {
                writer.user(session, realmId, userId);
            }

            @Override
            public void session(String realmId, String userId, String sessionId, boolean offline) {
                writer.session(session, realmId, userId, sessionId, offline);
            }

            @Override
            public void sealed(String realmId, SwitchyardPayload payload) {
                writer.sealed(session, realmId, payload);
            }
        };
    }

    /**
     * Records the current state that a validated request names in the request's transaction, without the guard, and returns the number of items
     * (R-RSY-1, R-RSY-2, D-383); the outbox sends them like every recorded change.
     */
    public static int record(KeycloakSession session, RealmModel realm, Recorder recorder, ResyncRequest request) {
        List<String> users = request.users() == null ? List.of() : request.users();
        List<ResyncRequest.Session> sessions = request.sessions() == null ? List.of() : request.sessions();
        List<SwitchyardPayload> items = read(session, realm, users, sessions, null);
        addRevokedTokens(session, tokens(request), items);
        if (!events(request).isEmpty() || !adminEvents(request).isEmpty()) {
            items.addAll(storedEvents(session.getProvider(EventStoreProvider.class), realm.getId(), request));
        }
        record(realm.getId(), items, recorder);
        LOG.infof("Resync in realm %s recorded %d entries", realm.getName(), items.size());
        return items.size();
    }

    // a deletion is read again too, as the send reads a user without a row as its deletion
    static void record(String realmId, List<SwitchyardPayload> items, Recorder recorder) {
        for (SwitchyardPayload item : items) {
            switch (item) {
                case UserUpsert user -> recorder.user(realmId, user.userId());
                case FederatedUserUpsert user -> recorder.user(realmId, user.userId());
                case UserDelete user -> recorder.user(realmId, user.userId());
                case SessionSync sync -> recorder.session(realmId, sync.userId(), sync.sessionId(), Boolean.TRUE.equals(sync.offline()));
                default -> recorder.sealed(realmId, item);
            }
        }
    }

    /**
     * Reads and sends the batch of the controller's resync of parked keys under the guard; a validated request is expected (R-RSY-7).
     */
    public static Outcome send(KeycloakSession session, RealmModel realm, Dispatcher dispatcher, ResyncRequest request) {
        Span span = Tracing.startDispatch(session);
        try (Scope ignored = span.makeCurrent()) {
            Outcome outcome = guardAndSend(session, realm, dispatcher, request);
            Tracing.outcome(span, outcome.status() / 100 == 2 ? "sent" : "rejected");
            return outcome;
        } finally {
            span.end();
        }
    }

    private static Outcome guardAndSend(KeycloakSession session, RealmModel realm, Dispatcher dispatcher, ResyncRequest request) {
        List<String> users = request.users() == null ? List.of() : request.users();
        List<ResyncRequest.Session> sessions = request.sessions() == null ? List.of() : request.sessions();
        Set<String> lockedUsers = new LinkedHashSet<>(users);
        sessions.stream().map(ResyncRequest.Session::userId).filter(Objects::nonNull).forEach(lockedUsers::add);
        List<String> lockedSessions = sessions.stream().map(ResyncRequest.Session::id).toList();
        long deadline = dispatcher.guard().deadline(dispatcher.config().dispatchTimeout());
        List<ResyncRequest.RevokedToken> tokens = tokens(request);
        AtomicReference<Outcome> outcome = new AtomicReference<>();
        if (lockedUsers.isEmpty() && lockedSessions.isEmpty()) {
            // R-SPI-43: revoked tokens and stored events name no user or session
            dispatcher.guard().unguarded(session, realm.getId(),
                    (guarded, guardedRealm, rows) -> outcome.set(send(guarded, guardedRealm, dispatcher, users, sessions, tokens, request, null)));
            return outcome.get() == null ? error(404, "not_found", "the realm no longer exists") : outcome.get();
        }
        boolean locked = dispatcher.guard().run(session, realm.getId(), lockedUsers, lockedSessions, deadline,
                (guarded, guardedRealm, rows) -> outcome.set(send(guarded, guardedRealm, dispatcher, users, sessions, tokens, request, rows)));
        if (!locked) {
            LOG.infof("Resync in realm %s: the guard timed out for users %s and sessions %s", realm.getName(), lockedUsers, lockedSessions);
            return error(503, "locked", "the rows of the users or sessions stayed locked for the dispatch timeout; retry the request");
        }
        return outcome.get() == null ? error(404, "not_found", "the realm no longer exists") : outcome.get();
    }

    private static Outcome send(KeycloakSession session, RealmModel realm, Dispatcher dispatcher, List<String> users,
            List<ResyncRequest.Session> sessions, List<ResyncRequest.RevokedToken> tokens, ResyncRequest request, Guard.Rows rows) {
        boolean withoutRows = rows != null && rows.isEmpty();
        try {
            List<SwitchyardPayload> items = read(session, realm, users, sessions, withoutRows ? null : rows);
            addRevokedTokens(session, tokens, items);
            if (!events(request).isEmpty() || !adminEvents(request).isEmpty()) {
                items.addAll(storedEvents(session.getProvider(EventStoreProvider.class), realm.getId(), request));
            }
            UUID batchId = UUID.randomUUID();
            SwitchyardBatch batch = batch(batchId, dispatcher, realm, items, withoutRows);
            byte[] body = MAPPER.writeValueAsBytes(batch);
            BatchSummary summary = BatchSummary.of(batchId, realm.getName(), batch.items());
            ClusterName source = dispatcher.config().cluster();
            Tracing.describe(Span.current(), batchId, realm.getName(), source, source.peer(), Version.VERSION, batch.items(), !withoutRows);
            if (withoutRows) {
                dispatcher.sentWithoutRows(summary);
            }
            HttpResponse<String> response = dispatcher.resync(realm.getName(), body, dispatcher.expectedQueue());
            LOG.infof("Resync of %s: the destination responded %d", summary, response.statusCode());
            return new Outcome(response.statusCode(), response.headers().firstValue("Content-Type").orElse("text/plain"), response.body());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        } catch (HttpTimeoutException e) {
            return error(502, "dispatch_failed", "the destination did not answer within the dispatch timeout; request the resync again");
        } catch (IOException e) {
            return error(502, "dispatch_failed", "the destination could not be reached: " + e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return error(502, "dispatch_failed", "interrupted while waiting for the destination");
        }
    }

    // R-WIRE-17: a resync carries the epoch the node records in, and its items no obligation, as the source keeps none for them
    private static SwitchyardBatch batch(UUID batchId, Dispatcher dispatcher, RealmModel realm, List<SwitchyardPayload> items, boolean unguarded) {
        CaptureRecord view = dispatcher.capture().view();
        return batch(batchId, dispatcher.cipher(), dispatcher.config().cluster(), view == null ? null : view.recordingEpoch(), realm.getName(), items, unguarded);
    }

    /** A resync batch whose items authenticate with the recording epoch that it names. */
    static SwitchyardBatch batch(UUID batchId, ItemCipher cipher, ClusterName source, String epoch, String realmName, List<SwitchyardPayload> items,
            boolean unguarded) {
        List<SwitchyardItem> sealed = items.stream()
                .map(item -> cipher.seal(SwitchyardBatch.SCHEMA_VERSION, realmName, Version.VERSION, epoch, null, null, item))
                .toList();
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, batchId, source, Version.VERSION, cipher.keyId(), realmName,
                Time.currentTimeMillis(), BatchItems.userIds(items), BatchItems.sessionIds(items), BatchItems.singleUseKeys(items), sealed, Boolean.TRUE,
                unguarded ? Boolean.TRUE : null, epoch, UUID.randomUUID());
    }

    // R-RSY-1: users with all their sessions first, then each session in both forms, a session's user ahead of its first SESSION_SYNC
    // R-SPI-32: under the lock, a session without a row is gone
    private static List<SwitchyardPayload> read(KeycloakSession session, RealmModel realm, List<String> users, List<ResyncRequest.Session> sessions,
            Guard.Rows rows) {
        List<SwitchyardPayload> items = new ArrayList<>();
        Set<String> emittedUsers = new HashSet<>();
        Set<String> emittedSessions = new HashSet<>();
        for (String userId : users) {
            UserModel user = addUser(session, realm, userId, emittedUsers, items);
            if (user != null) {
                addAllSessions(session, realm, user, emittedSessions, items);
            }
        }
        for (ResyncRequest.Session requested : sessions) {
            for (boolean offline : new boolean[] {false, true}) {
                if (emittedSessions.contains(key(requested.id(), offline))) {
                    continue;
                }
                UserSessionModel userSession = rows != null && !rows.session(requested.id(), offline) ? null
                        : offline
                        ? session.sessions().getOfflineUserSession(realm, requested.id())
                        : session.sessions().getUserSession(realm, requested.id());
                if (userSession == null) {
                    items.add(new SessionLogout(requested.id(), requested.userId(), offline ? Boolean.TRUE : null));
                } else {
                    UserModel user = userSession.getUser();
                    if (user != null) {
                        addUser(session, realm, user.getId(), emittedUsers, items);
                    }
                    items.add(SnapshotReader.session(userSession));
                }
            }
        }
        return items;
    }

    // R-RSY-5: only what the source still has, so a resync never revokes a token that was not revoked
    private static void addRevokedTokens(KeycloakSession session, List<ResyncRequest.RevokedToken> tokens, List<SwitchyardPayload> items) {
        long now = Time.currentTimeMillis();
        for (ResyncRequest.RevokedToken token : tokens) {
            if (token.expiresAt() > now && RevokedTokens.contains(session, token.id())) {
                items.add(new TokenRevoke(token.id(), token.expiresAt()));
            }
        }
    }

    // R-RSY-6: the events as stored, found by the time index; an event the store no longer holds is skipped
    static List<SwitchyardPayload> storedEvents(EventStoreProvider store, String realmId, ResyncRequest request) {
        List<SwitchyardPayload> items = new ArrayList<>();
        for (StoredEventRef ref : events(request)) {
            store.createQuery().realm(realmId).fromDate(ref.time()).toDate(ref.time()).getResultStream()
                    .filter(event -> ref.id().equals(event.getId())).findFirst()
                    .ifPresent(event -> items.add(StoredEvents.stored(event)));
        }
        for (StoredEventRef ref : adminEvents(request)) {
            store.createAdminQuery().realm(realmId).fromTime(ref.time()).toTime(ref.time()).getResultStream()
                    .filter(event -> ref.id().equals(event.getId())).findFirst()
                    .ifPresent(event -> items.add(StoredEvents.stored(event, event.getRepresentation() != null)));
        }
        return items;
    }

    // D-28: the target removes the user's sessions that the USER_SESSIONS item does not list
    private static void addAllSessions(KeycloakSession session, RealmModel realm, UserModel user, Set<String> emittedSessions, List<SwitchyardPayload> items) {
        List<UserSessionModel> online = session.sessions().getUserSessionsStream(realm, user).toList();
        List<UserSessionModel> offline = session.sessions().getOfflineUserSessionsStream(realm, user).toList();
        for (UserSessionModel userSession : online) {
            emittedSessions.add(key(userSession.getId(), false));
            items.add(SnapshotReader.session(userSession));
        }
        for (UserSessionModel userSession : offline) {
            emittedSessions.add(key(userSession.getId(), true));
            items.add(SnapshotReader.session(userSession));
        }
        items.add(new UserSessions(user.getId(), online.stream().map(UserSessionModel::getId).toList(),
                offline.stream().map(UserSessionModel::getId).toList()));
    }

    static String key(String sessionId, boolean offline) {
        return (offline ? "offline:" : "online:") + sessionId;
    }

    // Adds the user's item once; returns the model whose sessions follow it, or null if the item is a USER_DELETE or was added before
    static UserModel addUser(KeycloakSession session, RealmModel realm, String userId, Set<String> emittedUsers, List<SwitchyardPayload> items) {
        if (!emittedUsers.add(userId)) {
            return null;
        }
        UserModel local = UserStoragePrivateUtil.userLocalStorage(session).getUserById(realm, userId);
        SwitchyardPayload item = userItem(session, realm, userId, local);
        items.add(item);
        if (local != null) {
            return local;
        }
        return item instanceof FederatedUserUpsert federated ? DetachedFederatedUser.of(userId, federated.federationLink()) : null;
    }

    /**
     * The item of a user: a {@code USER_UPSERT} for a user with a local row, a {@code FEDERATED_USER_UPSERT} from federated storage for a user ID
     * of a federation, with empty sets if federated storage holds nothing for it, and a {@code USER_DELETE} otherwise (R-RSY-1).
     * It never calls the user federation provider.
     */
    static SwitchyardPayload userItem(KeycloakSession session, RealmModel realm, String userId, UserModel local) {
        if (local != null) {
            return SnapshotReader.user(session, realm, local);
        }
        if (!StorageId.isLocalStorage(userId)) {
            return SnapshotReader.federatedUser(session, realm, userId);
        }
        return new UserDelete(userId);
    }

    private static Outcome error(int status, String error, String reason) {
        try {
            return new Outcome(status, "application/json", MAPPER.writeValueAsString(Map.of("error", error, "reason", reason)));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
