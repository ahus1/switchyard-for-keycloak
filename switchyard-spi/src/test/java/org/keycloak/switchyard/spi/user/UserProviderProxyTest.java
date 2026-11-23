// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.user;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.keycloak.credential.CredentialModel;
import org.keycloak.credential.UserCredentialStore;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserProvider;
import org.keycloak.provider.Provider;

class UserProviderProxyTest {

    private static final RealmModel REALM = stub(RealmModel.class);
    private static final UserModel USER = stub(UserModel.class, "user-1");
    private static final CredentialModel CREDENTIAL = new CredentialModel();

    private final List<String> reported = new ArrayList<>();
    private final Store delegate = new Store();
    private final Object proxy = UserProviderProxy.wrap(delegate, (realm, userId, removed) -> {
        assertSame(REALM, realm);
        assertEquals("user-1", userId);
        reported.add(delegate.calls.getLast());
    }, id -> null);

    @Test
    void implementsTheInterfacesOfTheWholeClassHierarchy() {
        assertInstanceOf(UserCredentialStore.class, proxy, "of the superclass");
        assertInstanceOf(Greeting.class, proxy);
        assertInstanceOf(CompareAndSwap.class, proxy);
    }

    @Test
    void runsTheDelegatesDefaultMethods() {
        assertEquals("hello from store", ((Greeting) proxy).greet());
    }

    @Test
    void passesTheDelegatesExceptionsThroughUnchanged() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> ((UserCredentialStore) proxy).getStoredCredentialById(REALM, USER, "missing"));
        assertEquals("no missing", e.getMessage());
    }

    @Test
    void identityAndCloseActOnTheProxy() {
        assertTrue(proxy.equals(proxy));
        assertNotEquals(proxy, delegate);
        assertEquals(System.identityHashCode(proxy), proxy.hashCode());
        assertEquals("Switchyard(store)", proxy.toString());
        ((Provider) proxy).close();
        assertFalse(delegate.calls.contains("close"), "Keycloak closes the delegate");
    }

    @Test
    void reportsTheWritesThatTookEffect() {
        UserCredentialStore store = (UserCredentialStore) proxy;
        store.createCredential(REALM, USER, CREDENTIAL);
        store.updateCredential(REALM, USER, CREDENTIAL);
        store.getStoredCredentialsStream(REALM, USER);
        store.removeStoredCredential(REALM, USER, "absent");
        store.removeStoredCredential(REALM, USER, "present");
        store.moveCredentialTo(REALM, USER, "absent", null);
        store.moveCredentialTo(REALM, USER, "present", null);
        assertEquals(List.of("createCredential", "updateCredential", "removeStoredCredential present", "moveCredentialTo present"), reported);
    }

    // R-SPI-49, D-90: no Keycloak version has it yet, so a test interface stands for it
    @Test
    void reportsTheCompareAndSwapOnlyWhenItWrote() {
        CompareAndSwap store = (CompareAndSwap) proxy;
        assertFalse(store.updateCredential(REALM, USER, null, CREDENTIAL));
        assertTrue(store.updateCredential(REALM, USER, CREDENTIAL, CREDENTIAL));
        assertEquals(List.of("updateCredential swapped"), reported);
    }

    // R-SPI-50
    @Test
    void wrapsAProviderWithoutCredentials() {
        List<String> users = new ArrayList<>();
        UserProvider plain = (UserProvider) Proxy.newProxyInstance(UserProvider.class.getClassLoader(), new Class<?>[] {UserProvider.class},
                (proxy, method, args) -> null);
        UserProvider provider = UserProviderProxy.wrap(plain, (realm, userId, removed) -> users.add(userId), id -> null);
        provider.setNotBeforeForUser(REALM, USER, 1);
        assertEquals(List.of("user-1"), users);
    }

    // D-109
    @Test
    void reportsTheUserOfEachListedWrite() {
        List<String> users = new ArrayList<>();
        UserProvider provider = UserProviderProxy.wrap(provider(true),
                (realm, userId, removed) -> users.add((realm == null ? "" : "realm ") + userId + (removed ? " removed" : "")), id -> null);
        provider.addUser(REALM, "name");
        provider.addUser(REALM, "id", "name", true, true);
        provider.setNotBeforeForUser(REALM, USER, 1);
        provider.addFederatedIdentity(REALM, USER, null);
        provider.updateFederatedIdentity(REALM, USER, null);
        provider.removeFederatedIdentity(REALM, USER, "idp");
        provider.addConsent(REALM, "user-2", null);
        provider.updateConsent(REALM, "user-2", null);
        provider.revokeConsentForClient(REALM, "user-2", "client");
        provider.removeUser(REALM, USER);
        assertEquals(List.of("realm created", "realm created", "realm user-1", "realm user-1", "realm user-1", "realm user-1",
                "realm user-2", "realm user-2", "realm user-2", "realm user-1 removed"), users);
    }

    @Test
    void reportsNoWriteThatAnswersFalseOrThrows() {
        List<String> users = new ArrayList<>();
        UserProvider provider = UserProviderProxy.wrap(provider(false), (realm, userId, removed) -> users.add(userId), id -> null);
        provider.removeFederatedIdentity(REALM, USER, "idp");
        provider.revokeConsentForClient(REALM, "user-2", "client");
        provider.removeUser(REALM, USER);
        assertThrows(IllegalStateException.class, () -> provider.setNotBeforeForUser(REALM, USER, -1));
        assertEquals(List.of(), users);
    }

    @Test
    void reportsNoReadOrStructuralWrite() {
        List<String> users = new ArrayList<>();
        UserProvider provider = UserProviderProxy.wrap(provider(true), (realm, userId, removed) -> users.add(userId), id -> null);
        provider.getUserById(REALM, "user-1");
        provider.getConsentsStream(REALM, "user-1");
        provider.grantToAllUsers(REALM, null);
        provider.preRemove(REALM);
        provider.unlinkUsers(REALM, "component");
        assertEquals(List.of(), users);
    }

    // D-109: the factory logs each of them at startup
    @Test
    void namesTheMethodsInNoList() {
        assertEquals(Set.of(), UserProviderProxy.WRITES.unlisted(provider(true).getClass()), "every method of UserProvider is listed");
        assertEquals(Set.of("archiveUser/2"), UserProviderProxy.WRITES.unlisted(Archiving.class));
    }

    interface Archiving extends UserCredentialStore {
        void archiveUser(RealmModel realm, UserModel user);
    }

    // D-110
    @Test
    void wrapsTheReturnedModelsAloneAndInEachContainer() {
        List<String> users = new ArrayList<>();
        UserModel model = UserModelProxyTest.model("user-3");
        Finder finder = UserProviderProxy.<Finder>wrap(new FinderStore(model), (realm, userId, removed) -> users.add((realm == REALM ? "realm " : "") + userId),
                id -> null);
        List<UserModel> returned = new ArrayList<>();
        returned.add(finder.one(REALM));
        returned.add(finder.stream(REALM).findFirst().orElseThrow());
        returned.add(finder.list(REALM).getFirst());
        returned.add(finder.set(REALM).iterator().next());
        returned.add(finder.collection(REALM).iterator().next());
        for (UserModel each : returned) {
            assertTrue(Proxy.isProxyClass(each.getClass()) && Proxy.getInvocationHandler(each) instanceof UserModelProxy, "wrapped");
            each.setEnabled(false);
        }
        assertEquals(List.of("realm user-3", "realm user-3", "realm user-3", "realm user-3", "realm user-3"), users);
        assertEquals(List.of("other", "other"), finder.mixed(REALM), "other values pass unchanged");
    }

    @Test
    void wrapsAModelOnlyOnce() {
        UserModel model = UserModelProxyTest.model("user-3");
        UserModel once = UserModelProxy.wrap(model, REALM, (realm, userId, removed) -> { });
        Finder finder = UserProviderProxy.<Finder>wrap(new FinderStore(once), (realm, userId, removed) -> { }, id -> null);
        assertSame(once, finder.one(REALM));
    }

    @Test
    void comparesAWrappedModelEqualToItsModelBothWays() {
        UserModel model = UserModelProxyTest.model("user-3");
        UserModel wrapped = UserProviderProxy.<Finder>wrap(new FinderStore(model), (realm, userId, removed) -> { }, id -> null).one(REALM);
        assertNotSame(model, wrapped);
        assertEquals(model, wrapped);
        assertEquals(wrapped, model);
        assertEquals(model.hashCode(), wrapped.hashCode());
        assertEquals(model.toString(), wrapped.toString());
        assertNotEquals(UserModelProxyTest.model("user-4"), wrapped);
    }

    interface Finder extends UserCredentialStore {
        UserModel one(RealmModel realm);

        Stream<UserModel> stream(RealmModel realm);

        List<UserModel> list(RealmModel realm);

        Set<UserModel> set(RealmModel realm);

        Collection<UserModel> collection(RealmModel realm);

        List<String> mixed(RealmModel realm);
    }

    static final class FinderStore extends BaseStore implements Finder {

        private final UserModel model;

        FinderStore(UserModel model) {
            this.model = model;
        }

        @Override
        public UserModel one(RealmModel realm) {
            return model;
        }

        @Override
        public Stream<UserModel> stream(RealmModel realm) {
            return Stream.of(model);
        }

        @Override
        public List<UserModel> list(RealmModel realm) {
            return List.of(model);
        }

        @Override
        public Set<UserModel> set(RealmModel realm) {
            return Set.of(model);
        }

        @Override
        public Collection<UserModel> collection(RealmModel realm) {
            return new ArrayDeque<>(List.of(model));
        }

        @Override
        public List<String> mixed(RealmModel realm) {
            return List.of("other", "other");
        }
    }

    // A user provider whose boolean writes answer the given result and whose setNotBeforeForUser throws for a negative time
    private static UserProvider provider(boolean result) {
        UserModel created = stub(UserModel.class, "created");
        return (UserProvider) Proxy.newProxyInstance(UserProvider.class.getClassLoader(), new Class<?>[] {UserProvider.class, UserCredentialStore.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("setNotBeforeForUser") && (int) args[2] < 0) {
                        throw new IllegalStateException("negative");
                    }
                    if (method.getName().equals("addUser")) {
                        return created;
                    }
                    if (method.getReturnType() == boolean.class) {
                        return result;
                    }
                    return method.getReturnType() == Stream.class ? Stream.empty() : null;
                });
    }

    interface Greeting {
        String name();

        default String greet() {
            return "hello from " + name();
        }
    }

    interface CompareAndSwap {
        boolean updateCredential(RealmModel realm, UserModel user, CredentialModel oldCredential, CredentialModel newCredential);
    }

    static class BaseStore implements UserCredentialStore {

        final List<String> calls = new ArrayList<>();

        @Override
        public void updateCredential(RealmModel realm, UserModel user, CredentialModel cred) {
            calls.add("updateCredential");
        }

        @Override
        public CredentialModel createCredential(RealmModel realm, UserModel user, CredentialModel cred) {
            calls.add("createCredential");
            return cred;
        }

        @Override
        public boolean removeStoredCredential(RealmModel realm, UserModel user, String id) {
            calls.add("removeStoredCredential " + id);
            return id.equals("present");
        }

        @Override
        public CredentialModel getStoredCredentialById(RealmModel realm, UserModel user, String id) {
            throw new IllegalStateException("no " + id);
        }

        @Override
        public Stream<CredentialModel> getStoredCredentialsStream(RealmModel realm, UserModel user) {
            calls.add("getStoredCredentialsStream");
            return Stream.empty();
        }

        @Override
        public Stream<CredentialModel> getStoredCredentialsByTypeStream(RealmModel realm, UserModel user, String type) {
            return Stream.empty();
        }

        @Override
        public CredentialModel getStoredCredentialByNameAndType(RealmModel realm, UserModel user, String name, String type) {
            return null;
        }

        @Override
        public boolean moveCredentialTo(RealmModel realm, UserModel user, String id, String newPreviousCredentialId) {
            calls.add("moveCredentialTo " + id);
            return id.equals("present");
        }

        @Override
        public void close() {
            calls.add("close");
        }
    }

    static final class Store extends BaseStore implements Greeting, CompareAndSwap {

        @Override
        public String name() {
            return "store";
        }

        @Override
        public boolean updateCredential(RealmModel realm, UserModel user, CredentialModel oldCredential, CredentialModel newCredential) {
            calls.add("updateCredential swapped");
            return oldCredential != null;
        }

        @Override
        public String toString() {
            return "store";
        }
    }

    private static <T> T stub(Class<T> type) {
        return stub(type, null);
    }

    private static <T> T stub(Class<T> type, String id) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (proxy, method, args) -> method.getName().equals("getId") ? id : null));
    }
}
