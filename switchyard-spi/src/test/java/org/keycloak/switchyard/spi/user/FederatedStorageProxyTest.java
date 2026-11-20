// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.user;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.keycloak.component.ComponentModel;
import org.keycloak.credential.CredentialModel;
import org.keycloak.credential.UserCredentialStore;
import org.keycloak.models.ClientModel;
import org.keycloak.models.ClientScopeModel;
import org.keycloak.models.GroupModel;
import org.keycloak.models.IdentityProviderModel;
import org.keycloak.models.ProtocolMapperModel;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RoleModel;
import org.keycloak.models.UserModel;
import org.keycloak.storage.federated.UserFederatedStorageProvider;

class FederatedStorageProxyTest {

    private static final RealmModel REALM = stub(RealmModel.class, null);
    private static final UserModel USER = stub(UserModel.class, "f:c:fred");
    private static final CredentialModel CREDENTIAL = new CredentialModel();

    private final List<String> users = new ArrayList<>();

    private Storage storage(boolean result) {
        return FederatedStorageProxy.wrap(delegate(result),
                (realm, userId, removed) -> users.add((realm == REALM ? "realm " : "") + userId + (removed ? " removed" : "")),
                id -> id.equals("ivc1") ? "f:c:fred" : null);
    }

    // D-109, R-SPI-61
    @Test
    void reportsTheUserOfEachListedWrite() {
        Storage storage = storage(true);
        storage.setSingleAttribute(REALM, "u1", "a", "v");
        storage.setAttribute(REALM, "u1", "a", List.of("v"));
        storage.removeAttribute(REALM, "u1", "a");
        storage.addFederatedIdentity(REALM, "u1", null);
        storage.updateFederatedIdentity(REALM, "u1", null);
        storage.removeFederatedIdentity(REALM, "u1", "idp");
        storage.addConsent(REALM, "u1", null);
        storage.updateConsent(REALM, "u1", null);
        storage.revokeConsentForClient(REALM, "u1", "client");
        storage.setNotBeforeForUser(REALM, "u1", 5);
        storage.joinGroup(REALM, "u1", null);
        storage.leaveGroup(REALM, "u1", null);
        storage.addRequiredAction(REALM, "u1", "VERIFY_EMAIL");
        storage.removeRequiredAction(REALM, "u1", "VERIFY_EMAIL");
        storage.grantRole(REALM, "u1", null);
        storage.deleteRoleMapping(REALM, "u1", null);
        storage.createCredential(REALM, "u1", CREDENTIAL);
        storage.updateCredential(REALM, "u1", CREDENTIAL);
        storage.removeStoredCredential(REALM, "u1", "c1");
        assertEquals(19, users.size());
        assertEquals(Set.of("realm u1"), Set.copyOf(users));
    }

    // the store by user model, which Keycloak's credential manager uses for a user without import
    @Test
    void reportsTheWritesOfTheUserCredentialStore() {
        UserCredentialStore store = storage(true);
        store.createCredential(REALM, USER, CREDENTIAL);
        store.updateCredential(REALM, USER, CREDENTIAL);
        store.removeStoredCredential(REALM, USER, "c1");
        store.moveCredentialTo(REALM, USER, "c1", null);
        store.getStoredCredentialsStream(REALM, USER);
        assertEquals(List.of("realm f:c:fred", "realm f:c:fred", "realm f:c:fred", "realm f:c:fred"), users);
    }

    // R-SPI-61, D-61: no Keycloak version has it yet, so a test interface stands for it
    @Test
    void reportsTheCompareAndSwapOnlyWhenItWrote() {
        storage(false).updateCredential(REALM, USER, CREDENTIAL, CREDENTIAL);
        assertEquals(List.of(), users);
        storage(true).updateCredential(REALM, USER, CREDENTIAL, CREDENTIAL);
        assertEquals(List.of("realm f:c:fred"), users);
    }

    // D-113: 26.8.2's removal by issued credential ID, whose owner the proxy reads before the removal
    @Test
    void reportsTheOwnerOfARemovedIssuedCredential() {
        storage(false).removeIssuedVerifiableCredential("ivc1");
        assertEquals(List.of(), users);
        storage(true).removeIssuedVerifiableCredential("unknown");
        assertEquals(List.of(), users);
        storage(true).removeIssuedVerifiableCredential("ivc1");
        assertEquals(List.of("f:c:fred"), users);
        Storage failing = FederatedStorageProxy.wrap(delegate(true), (realm, userId, removed) -> users.add(userId), id -> {
            throw new IllegalStateException("no database");
        });
        assertEquals(true, failing.removeIssuedVerifiableCredential("ivc1"), "the removal runs without the capture");
        assertEquals(List.of("f:c:fred"), users);
    }

    @Test
    void reportsNoWriteThatAnswersFalseOrThrows() {
        Storage storage = storage(false);
        storage.removeFederatedIdentity(REALM, "u1", "idp");
        storage.revokeConsentForClient(REALM, "u1", "client");
        storage.removeStoredCredential(REALM, "u1", "c1");
        storage.removeStoredCredential(REALM, USER, "c1");
        storage.moveCredentialTo(REALM, USER, "c1", null);
        assertThrows(IllegalStateException.class, () -> storage.setNotBeforeForUser(REALM, "u1", -1));
        assertEquals(List.of(), users);
    }

    // R-SPI-62, R-SPI-63
    @Test
    void preRemovalOfAUserIsADeleteAndTheOthersCaptureNothing() {
        Storage storage = storage(true);
        storage.preRemove(REALM);
        storage.preRemove(REALM, stub(GroupModel.class, "g1"));
        storage.preRemove(REALM, stub(RoleModel.class, "r1"));
        storage.preRemove(REALM, stub(ClientModel.class, "c1"));
        storage.preRemove(new ProtocolMapperModel());
        storage.preRemove(stub(ClientScopeModel.class, "s1"));
        storage.preRemove(REALM, new ComponentModel());
        storage.preRemove(REALM, new IdentityProviderModel());
        assertEquals(List.of(), users);
        storage.preRemove(REALM, USER);
        assertEquals(List.of("realm f:c:fred removed"), users);
    }

    @Test
    void reportsNoRead() {
        Storage storage = storage(true);
        storage.getAttributes(REALM, "u1");
        storage.getStoredCredentialsStream(REALM, "u1");
        storage.getRequiredActionsStream(REALM, "u1");
        storage.getStoredUsersCount(REALM);
        assertEquals(List.of(), users);
    }

    @Test
    void implementsTheStoragesInterfacesAndUnwrapsToItsDelegate() {
        Storage delegate = delegate(true);
        Storage storage = FederatedStorageProxy.wrap(delegate, (realm, userId, removed) -> { }, id -> null);
        assertInstanceOf(UserFederatedStorageProvider.class, storage);
        assertInstanceOf(UserCredentialStore.class, storage);
        assertSame(delegate, FederatedStorageProxy.unwrap(storage));
        assertSame(delegate, FederatedStorageProxy.unwrap(delegate));
    }

    // D-109: the factory logs each of them at startup
    @Test
    void namesTheMethodsInNoList() {
        assertEquals(Set.of(), FederatedStorageProxy.WRITES.unlisted(Storage.class), "every method of 26.6.4's interfaces is listed");
        assertEquals(Set.of("archiveUser/2"), FederatedStorageProxy.WRITES.unlisted(Archiving.class));
    }

    interface Storage extends UserFederatedStorageProvider, UserCredentialStore {
        boolean updateCredential(RealmModel realm, UserModel user, CredentialModel expected, CredentialModel updated);

        boolean removeIssuedVerifiableCredential(String issuedCredentialId);
    }

    interface Archiving extends UserFederatedStorageProvider {
        void archiveUser(RealmModel realm, String userId);
    }

    private static Storage delegate(boolean result) {
        return (Storage) Proxy.newProxyInstance(Storage.class.getClassLoader(), new Class<?>[] {Storage.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("setNotBeforeForUser") && (int) args[2] < 0) {
                        throw new IllegalStateException("negative");
                    }
                    if (method.getReturnType() == boolean.class) {
                        return result;
                    }
                    if (method.getReturnType() == int.class) {
                        return 0;
                    }
                    return method.getReturnType() == Stream.class ? Stream.empty() : null;
                });
    }

    private static <T> T stub(Class<T> type, String id) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (proxy, method, args) -> method.getName().equals("getId") ? id : null));
    }
}
