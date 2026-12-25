// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.Test;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.credential.CredentialModel;
import org.keycloak.events.Event;
import org.keycloak.events.EventQuery;
import org.keycloak.events.EventStoreProvider;
import org.keycloak.events.EventType;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.events.admin.AdminEventQuery;
import org.keycloak.events.admin.OperationType;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.storage.federated.UserFederatedStorageProvider;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CredentialSnapshot;
import org.keycloak.switchyard.common.FederatedUserUpsert;
import org.keycloak.switchyard.common.ResyncRequest;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.StoredAdminEvent;
import org.keycloak.switchyard.common.StoredEvent;
import org.keycloak.switchyard.common.StoredEventRef;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.TokenRevoke;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserSessions;
import org.keycloak.switchyard.common.UserUpsert;
import org.keycloak.switchyard.spi.ItemCipher;

/** R-RSY-4 … R-RSY-6; the endpoint and its authorization are covered on the containers by {@code ResyncIT}. */
class ResyncTest {

    private static final RealmModel REALM = stub(RealmModel.class, (name, args) -> null);

    @Test
    void requestWithinTheMaximumIsValid() {
        assertNull(Resync.validate(new ResyncRequest(List.of("u1"), List.of(new ResyncRequest.Session("s1", null))), 2));
    }

    @Test
    void emptyOversizedAndBlankRequestsAreRejected() {
        assertEquals("the request names no users, sessions, revoked tokens or stored events", Resync.validate(new ResyncRequest(null, List.of()), 2));
        assertEquals("the request names 3 entries, more than the maximum of 2",
                Resync.validate(new ResyncRequest(List.of("u1", "u2"), List.of(new ResyncRequest.Session("s1", "u1"))), 2));
        assertEquals("the request names a user or session without an ID",
                Resync.validate(new ResyncRequest(List.of(), List.of(new ResyncRequest.Session(" ", "u1"))), 2));
    }

    // R-RSY-5
    @Test
    void revokedTokensAloneAreValidAndCountTowardsTheMaximum() {
        assertNull(Resync.validate(new ResyncRequest(List.of(), List.of(), List.of(new ResyncRequest.RevokedToken("t1", 1L))), 2));
        assertEquals("the request names 3 entries, more than the maximum of 2", Resync.validate(new ResyncRequest(List.of("u1"), List.of(),
                List.of(new ResyncRequest.RevokedToken("t1", 1L), new ResyncRequest.RevokedToken("t2", 1L))), 2));
        assertEquals("the request names a revoked token without an ID or expiry time",
                Resync.validate(new ResyncRequest(null, null, List.of(new ResyncRequest.RevokedToken("t1", null))), 2));
    }

    // R-RSY-6
    @Test
    void storedEventsAloneAreValidAndCountTowardsTheMaximum() {
        assertNull(Resync.validate(new ResyncRequest(null, null, null, List.of(new StoredEventRef("e1", 1L)), List.of(new StoredEventRef("a1", 1L))), 2));
        assertEquals("the request names 3 entries, more than the maximum of 2", Resync.validate(new ResyncRequest(List.of("u1"), null, null,
                List.of(new StoredEventRef("e1", 1L)), List.of(new StoredEventRef("a1", 1L))), 2));
        assertEquals("the request names a stored event without an ID or time",
                Resync.validate(new ResyncRequest(null, null, null, null, List.of(new StoredEventRef(" ", 1L))), 2));
        assertEquals("the request names a stored event without an ID or time",
                Resync.validate(new ResyncRequest(null, null, null, List.of(new StoredEventRef("e1", 0L)), null), 2));
    }

    @Test
    void itemsOfAResyncAuthenticateWithTheEpochThatTheBatchNames() throws Exception {
        ItemCipher cipher = new ItemCipher(new SecretKeySpec(new byte[32], "AES"));
        StoredEvent event = new StoredEvent(new StoredEvent.Event("e1", 1000L, "LOGIN", "realm-1", null, null, null, null, null, null));
        String epoch = UUID.randomUUID().toString();

        SwitchyardBatch batch = Resync.batch(UUID.randomUUID(), cipher, ClusterName.BLUE, epoch, "realm", List.of(event), false);

        assertEquals(epoch, batch.recordingEpoch());
        assertEquals(event, cipher.open(batch, batch.items().get(0)));
    }

    @Test
    void storedEventsAreReadAsStoredAndOnesTheSourceDoesNotHoldAreSkipped() {
        Event login = new Event();
        login.setId("e1");
        login.setTime(1000L);
        login.setType(EventType.LOGIN);
        login.setRealmId("realm-1");
        Event other = new Event();
        other.setId("e-other");
        other.setTime(1000L);
        other.setType(EventType.LOGOUT);
        AdminEvent update = new AdminEvent();
        update.setId("a1");
        update.setTime(2000L);
        update.setRealmId("realm-1");
        update.setOperationType(OperationType.UPDATE);
        update.setResourceTypeAsString("USER");
        update.setRepresentation("{}");
        List<Object> bounds = new ArrayList<>();
        EventStoreProvider store = stub(EventStoreProvider.class, (name, args) -> switch (name) {
            case "createQuery" -> query(EventQuery.class, bounds, Map.of(1000L, List.of(other, login)));
            case "createAdminQuery" -> query(AdminEventQuery.class, bounds, Map.of(2000L, List.of(update)));
            default -> null;
        });

        List<SwitchyardPayload> items = Resync.storedEvents(store, "realm-1", new ResyncRequest(null, null, null,
                List.of(new StoredEventRef("e1", 1000L), new StoredEventRef("e-gone", 1000L)), List.of(new StoredEventRef("a1", 2000L))));

        assertEquals(List.of(new StoredEvent(new StoredEvent.Event("e1", 1000L, "LOGIN", "realm-1", null, null, null, null, null, null)),
                new StoredAdminEvent(new StoredAdminEvent.Event("a1", 2000L, "realm-1", null, "UPDATE", "USER", null, "{}", null, null))), items);
        assertEquals(List.of("realm-1", 1000L, 1000L, "realm-1", 1000L, 1000L, "realm-1", 2000L, 2000L), bounds, "the realm and the time as both bounds");
    }

    @Test
    void userWithoutImportGetsItsFederatedStorageWithoutCallingTheFederation() {
        String userId = "f:component-1:fred";
        CredentialModel otp = new CredentialModel();
        otp.setId("cred-1");
        otp.setType("otp");
        otp.setUserLabel("Phone");
        otp.setCreatedDate(5L);
        otp.setSecretData("{}");
        otp.setCredentialData("{}");
        UserFederatedStorageProvider storage = stub(UserFederatedStorageProvider.class, (name, args) -> switch (name) {
            case "getAttributes" -> new MultivaluedHashMap<>(Map.of("firstName", List.of("Fred")));
            case "getRequiredActionsStream" -> Stream.of("VERIFY_EMAIL", "CONFIGURE_TOTP");
            case "getStoredCredentialsStream" -> Stream.of(otp);
            case "getNotBeforeOfUser" -> 7;
            default -> empty(name);
        });

        assertEquals(new FederatedUserUpsert(userId, "component-1", 7, Map.of("firstName", List.of("Fred")), List.of("CONFIGURE_TOTP", "VERIFY_EMAIL"),
                List.of(new CredentialSnapshot("cred-1", "otp", "Phone", 5L, "{}", "{}")), List.of(), List.of(), Map.of(), List.of(), List.of(),
                List.of(), List.of(), null, null), Resync.userItem(session(storage), REALM, userId, null));
    }

    @Test
    void userWithoutImportAndWithoutFederatedDataGetsEmptySets() {
        UserFederatedStorageProvider storage = stub(UserFederatedStorageProvider.class, (name, args) -> name.equals("getNotBeforeOfUser") ? 0 : empty(name));

        assertEquals(new FederatedUserUpsert("f:component-1:fiona", "component-1", 0, Map.of(), List.of(), List.of(), List.of(), List.of(), Map.of(),
                List.of(), List.of(), List.of(), List.of(), null, null), Resync.userItem(session(storage), REALM, "f:component-1:fiona", null));
    }

    @Test
    void localUserIdWithoutARowIsADelete() {
        assertEquals(new UserDelete("u-1"), Resync.userItem(session(null), REALM, "u-1", null));
    }

    // R-RSY-1, D-383: users and sessions are read again when sent, so a deletion or a session gone by then reaches the peer as it is then
    @Test
    void anAdministratorsResyncRecordsUsersAndSessionsAsSnapshotsAndTheRestSealed() {
        List<String> recorded = new ArrayList<>();
        Resync.Recorder recorder = new Resync.Recorder() {
            @Override
            public void user(String realmId, String userId) {
                recorded.add(realmId + " user " + userId);
            }

            @Override
            public void session(String realmId, String userId, String sessionId, boolean offline) {
                recorded.add(realmId + " session " + sessionId + " of " + userId + (offline ? " offline" : ""));
            }

            @Override
            public void sealed(String realmId, SwitchyardPayload payload) {
                recorded.add(realmId + " sealed " + payload);
            }
        };
        UserUpsert user = new UserUpsert("u-1", "alice", null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null);
        SessionSync online = new SessionSync("s-1", "u-1", null, null, null, null, null, null, null, Map.of(), List.of(), null);
        SessionSync offline = new SessionSync("s-1", "u-1", null, null, null, null, null, null, null, Map.of(), List.of(), Boolean.TRUE);
        UserSessions sessions = new UserSessions("u-1", List.of("s-1"), List.of("s-1"));
        SessionLogout gone = new SessionLogout("s-2", "u-2", null);
        TokenRevoke revoke = new TokenRevoke("t-1", 1L);

        Resync.record("realm-1", List.of(user, online, offline, sessions, new UserDelete("u-2"), gone, revoke), recorder);

        assertEquals(List.of("realm-1 user u-1", "realm-1 session s-1 of u-1", "realm-1 session s-1 of u-1 offline", "realm-1 sealed " + sessions,
                "realm-1 user u-2", "realm-1 sealed " + gone, "realm-1 sealed " + revoke), recorded);
    }

    // a session that offers only federated storage, so a call of the user provider, which reaches the federation, fails the test
    private static KeycloakSession session(UserFederatedStorageProvider storage) {
        return stub(KeycloakSession.class, (name, args) -> {
            if (name.equals("getProvider") && args.length == 1 && args[0] == UserFederatedStorageProvider.class) {
                return storage;
            }
            throw new UnsupportedOperationException(name);
        });
    }

    private static Object empty(String name) {
        if (name.equals("getAttributes")) {
            return new MultivaluedHashMap<String, String>();
        }
        if (name.endsWith("Stream")) {
            return Stream.empty();
        }
        throw new UnsupportedOperationException(name);
    }

    // A query that records its realm and bounds and returns the events stored at its lower bound.
    private static <Q> Q query(Class<Q> type, List<Object> bounds, Map<Long, List<?>> stored) {
        long[] time = new long[1];
        return stub(type, (name, args) -> {
            switch (name) {
                case "realm" -> bounds.add(args[0]);
                case "fromDate", "fromTime" -> {
                    time[0] = (Long) args[0];
                    bounds.add(args[0]);
                }
                case "toDate", "toTime" -> bounds.add(args[0]);
                case "getResultStream" -> {
                    return stored.getOrDefault(time[0], List.of()).stream();
                }
                default -> throw new UnsupportedOperationException(name);
            }
            return null;
        }, true);
    }

    private interface Handler {
        Object handle(String name, Object[] args);
    }

    private static <T> T stub(Class<T> type, Handler handler) {
        return stub(type, handler, false);
    }

    // a fluent stub returns itself where the handler returns nothing
    private static <T> T stub(Class<T> type, Handler handler, boolean fluent) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
            Object result = handler.handle(method.getName(), args);
            return result == null && fluent && method.getReturnType() == type ? proxy : result;
        }));
    }
}
