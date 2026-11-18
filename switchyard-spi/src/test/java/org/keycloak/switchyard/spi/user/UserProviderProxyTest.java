// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.user;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.keycloak.credential.CredentialModel;
import org.keycloak.credential.UserCredentialStore;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.provider.Provider;

class UserProviderProxyTest {

    private static final RealmModel REALM = stub(RealmModel.class);
    private static final UserModel USER = stub(UserModel.class);
    private static final CredentialModel CREDENTIAL = new CredentialModel();

    private final List<String> reported = new ArrayList<>();
    private final Store delegate = new Store();
    private final Object proxy = UserProviderProxy.wrap(delegate, (realm, user) -> {
        assertSame(REALM, realm);
        assertSame(USER, user);
        reported.add(delegate.calls.getLast());
    });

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

    @Test
    void leavesAProviderWithoutCredentialsUnwrapped() {
        Provider provider = () -> {
        };
        assertSame(provider, UserProviderProxy.wrap(provider, (realm, user) -> reported.add("unexpected")));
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
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> null));
    }
}
