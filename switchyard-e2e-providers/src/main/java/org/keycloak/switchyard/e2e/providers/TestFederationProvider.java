// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e.providers;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.jboss.logging.Logger;
import org.keycloak.component.ComponentModel;
import org.keycloak.credential.CredentialInput;
import org.keycloak.credential.CredentialInputValidator;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.credential.PasswordCredentialModel;
import org.keycloak.storage.StorageId;
import org.keycloak.storage.UserStorageProvider;
import org.keycloak.storage.adapter.AbstractUserAdapterFederatedStorage;
import org.keycloak.storage.user.UserLookupProvider;
import org.keycloak.storage.user.UserRegistrationProvider;

/**
 * Users without import: Keycloak keeps every field but the username in federated storage (D-118).
 * The email and names default to values derived from the username, so a login needs no profile update.
 * New users stay local, and a removal only drops the user's local data, because the configured users are fixed.
 */
public final class TestFederationProvider implements UserStorageProvider, UserLookupProvider, CredentialInputValidator, UserRegistrationProvider {

    private static final Logger LOG = Logger.getLogger(TestFederationProvider.class);

    private final KeycloakSession session;
    private final ComponentModel model;
    private final Map<String, String> passwords;

    TestFederationProvider(KeycloakSession session, ComponentModel model) {
        this.session = session;
        this.model = model;
        this.passwords = model.getConfig().getList(TestFederationProviderFactory.USERS).stream()
                .map(entry -> entry.split(":", 2))
                .filter(parts -> parts.length == 2)
                .collect(Collectors.toMap(parts -> parts[0], parts -> parts[1], (first, second) -> first));
    }

    @Override
    public UserModel getUserById(RealmModel realm, String id) {
        return getUserByUsername(realm, new StorageId(id).getExternalId());
    }

    @Override
    public UserModel getUserByUsername(RealmModel realm, String username) {
        if (username == null || !passwords.containsKey(username)) {
            return null;
        }
        return new AbstractUserAdapterFederatedStorage(session, realm, model) {
            @Override
            public String getUsername() {
                return username;
            }

            @Override
            public void setUsername(String ignored) {
            }

            @Override
            public String getFirstAttribute(String name) {
                String stored = super.getFirstAttribute(name);
                return stored == null ? defaults(username).get(name) : stored;
            }

            @Override
            public Stream<String> getAttributeStream(String name) {
                List<String> stored = super.getAttributeStream(name).toList();
                return stored.isEmpty() && defaults(username).containsKey(name) ? Stream.of(defaults(username).get(name)) : stored.stream();
            }

            @Override
            public Map<String, List<String>> getAttributes() {
                Map<String, List<String>> attributes = new HashMap<>(super.getAttributes());
                // the base class lists the email and the names with a null value when none is stored
                defaults(username).forEach((name, value) -> {
                    List<String> stored = attributes.get(name);
                    if (stored == null || stored.stream().allMatch(Objects::isNull)) {
                        attributes.put(name, List.of(value));
                    }
                });
                return attributes;
            }
        };
    }

    // the realm's user profile asks for these, and federated storage holds a value only once one is set
    private static Map<String, String> defaults(String username) {
        return Map.of(UserModel.EMAIL, username + "@example.org", UserModel.FIRST_NAME, "Federated", UserModel.LAST_NAME, username);
    }

    @Override
    public UserModel getUserByEmail(RealmModel realm, String email) {
        return null;
    }

    @Override
    public boolean supportsCredentialType(String credentialType) {
        return PasswordCredentialModel.TYPE.equals(credentialType);
    }

    @Override
    public boolean isConfiguredFor(RealmModel realm, UserModel user, String credentialType) {
        return supportsCredentialType(credentialType) && passwords.containsKey(user.getUsername());
    }

    @Override
    public boolean isValid(RealmModel realm, UserModel user, CredentialInput input) {
        return supportsCredentialType(input.getType()) && input.getChallengeResponse() != null
                && input.getChallengeResponse().equals(passwords.get(user.getUsername()));
    }

    @Override
    public UserModel addUser(RealmModel realm, String username) {
        return null;
    }

    @Override
    public boolean removeUser(RealmModel realm, UserModel user) {
        // the tests check that an apply never removes a user from the federation (R-APL-11)
        LOG.infof("The test federation removes the user %s", user.getId());
        return passwords.containsKey(user.getUsername());
    }

    @Override
    public void close() {
    }
}
