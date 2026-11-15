// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jboss.logging.Logger;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.storage.UserStoragePrivateUtil;
import org.keycloak.switchyard.common.BatchSummary;
import org.keycloak.switchyard.common.ResyncRequest;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserSessions;
import org.keycloak.switchyard.spi.UserLocks;

/**
 * Builds a batch from the current state of the users and sessions an administrator names, and sends it to the proxy
 * (R-RSY-1, R-RSY-2, R-RSY-4).
 */
public final class Resync {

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
    public static String validate(ResyncRequest request, int maxEntries) {
        if (request == null) {
            return "the request names no users and no sessions";
        }
        List<String> users = request.users() == null ? List.of() : request.users();
        List<ResyncRequest.Session> sessions = request.sessions() == null ? List.of() : request.sessions();
        int entries = users.size() + sessions.size();
        if (entries == 0) {
            return "the request names no users and no sessions";
        }
        if (entries > maxEntries) {
            return "the request names " + entries + " entries, more than the maximum of " + maxEntries;
        }
        if (users.stream().anyMatch(Resync::blank) || sessions.stream().anyMatch(s -> s == null || blank(s.id()))) {
            return "the request names a user or session without an ID";
        }
        return null;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * Reads and sends the batch under the user locks; a validated request is expected.
     */
    public static Outcome send(KeycloakSession session, RealmModel realm, Dispatcher dispatcher, ResyncRequest request) {
        List<String> users = request.users() == null ? List.of() : request.users();
        List<ResyncRequest.Session> sessions = request.sessions() == null ? List.of() : request.sessions();
        Set<String> lockedUsers = new LinkedHashSet<>(users);
        sessions.stream().map(ResyncRequest.Session::userId).filter(Objects::nonNull).forEach(lockedUsers::add);
        UserLocks.Held held = dispatcher.locks().acquire(lockedUsers, dispatcher.config().dispatchTimeout());
        try {
            List<SwitchyardPayload> items = read(session, realm, users, sessions);
            UUID batchId = UUID.randomUUID();
            byte[] body = MAPPER.writeValueAsBytes(CaptureContext.batch(batchId, dispatcher, realm, items, Boolean.TRUE));
            BatchSummary summary = BatchSummary.of(batchId, realm.getName(), items);
            HttpResponse<String> response = dispatcher.resync(body);
            LOG.infof("Resync of %s: the proxy responded %d", summary, response.statusCode());
            return new Outcome(response.statusCode(), response.headers().firstValue("Content-Type").orElse("text/plain"), response.body());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        } catch (IOException e) {
            return error(502, "dispatch_failed", "the proxy could not be reached: " + e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return error(502, "dispatch_failed", "interrupted while waiting for the proxy");
        } finally {
            held.release();
        }
    }

    // R-RSY-1: users with all their sessions first, then each session in both forms, a session's user ahead of its first SESSION_SYNC
    private static List<SwitchyardPayload> read(KeycloakSession session, RealmModel realm, List<String> users, List<ResyncRequest.Session> sessions) {
        List<SwitchyardPayload> items = new ArrayList<>();
        Set<String> emittedUsers = new HashSet<>();
        Set<String> emittedSessions = new HashSet<>();
        for (String userId : users) {
            addUser(session, realm, userId, emittedUsers, items);
            UserModel user = session.users().getUserById(realm, userId);
            if (user != null) {
                addAllSessions(session, realm, user, emittedSessions, items);
            }
        }
        for (ResyncRequest.Session requested : sessions) {
            for (boolean offline : new boolean[] {false, true}) {
                if (emittedSessions.contains(key(requested.id(), offline))) {
                    continue;
                }
                UserSessionModel userSession = offline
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

    private static String key(String sessionId, boolean offline) {
        return (offline ? "offline:" : "online:") + sessionId;
    }

    // R-SPI-24: a user without a local copy has nothing the target could store, but it still exists
    private static void addUser(KeycloakSession session, RealmModel realm, String userId, Set<String> emittedUsers, List<SwitchyardPayload> items) {
        if (!emittedUsers.add(userId)) {
            return;
        }
        UserModel local = UserStoragePrivateUtil.userLocalStorage(session).getUserById(realm, userId);
        if (local != null) {
            items.add(SnapshotReader.user(session, realm, local));
        } else if (session.users().getUserById(realm, userId) == null) {
            items.add(new UserDelete(userId));
        }
    }

    private static Outcome error(int status, String error, String reason) {
        try {
            return new Outcome(status, "application/json", MAPPER.writeValueAsString(Map.of("error", error, "reason", reason)));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
