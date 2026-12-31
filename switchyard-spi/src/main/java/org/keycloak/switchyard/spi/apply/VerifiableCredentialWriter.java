// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import jakarta.persistence.EntityManager;
import org.jboss.logging.Logger;
import org.keycloak.common.util.Time;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserProvider;
import org.keycloak.storage.StorageId;
import org.keycloak.storage.UserStoragePrivateUtil;
import org.keycloak.storage.UserStorageUtil;
import org.keycloak.storage.jpa.entity.FederatedUser;
import org.keycloak.switchyard.common.IssuedVerifiableCredentialSnapshot;
import org.keycloak.switchyard.common.MissingReference;
import org.keycloak.switchyard.common.VerifiableCredentialSnapshot;
import org.keycloak.switchyard.spi.user.FederatedStorageProxy;
import org.keycloak.switchyard.spi.user.VerifiableCredentials;

/**
 * Makes the verifiable credentials of a stored user or a user without import, and the credentials issued from them, equal to the item's
 * (R-APL-26, R-APL-27, D-113).
 * <p>
 * Removals go through {@code session.users()}, which also removes the credentials issued from a removed verifiable credential; the rows
 * that remain are written with their IDs, as Keycloak's own writes generate new ones, and the user's cached verifiable credentials are
 * invalidated at the end.
 */
final class VerifiableCredentialWriter {

    private static final Logger LOG = Logger.getLogger(VerifiableCredentialWriter.class);

    private final KeycloakSession session;
    private final RealmModel realm;
    private final String sourceVersion;

    VerifiableCredentialWriter(KeycloakSession session, RealmModel realm, String sourceVersion) {
        this.session = session;
        this.realm = realm;
        this.sourceVersion = sourceVersion;
    }

    void apply(String userId, List<VerifiableCredentialSnapshot> credentials, List<IssuedVerifiableCredentialSnapshot> issued) {
        if (credentials == null && issued == null) {
            return;
        }
        VerifiableCredentials vc = VerifiableCredentials.get();
        if (!vc.stored()) {
            if (!isEmpty(credentials) || !isEmpty(issued)) {
                LOG.warnf("User %s has verifiable credentials on the source's Keycloak %s, which this Keycloak version does not store", userId,
                        sourceVersion);
            }
            return;
        }
        List<VerifiableCredentialSnapshot> wantedCredentials = credentials == null ? List.of() : credentials;
        for (VerifiableCredentialSnapshot credential : wantedCredentials) {
            if (realm.getClientScopeById(credential.clientScopeId()) == null) {
                throw new MissingReferenceException(MissingReference.Kind.CLIENT_SCOPE, credential.clientScopeId(), "client scope " + credential.clientScopeId() + " does not exist");
            }
        }
        boolean federated = !StorageId.isLocalStorage(userId);
        Object storage = federated
                ? FederatedStorageProxy.unwrap(UserStorageUtil.userFederatedStorage(session))
                : UserStoragePrivateUtil.userLocalStorage(session);
        EntityManager em = session.getProvider(JpaConnectionProvider.class).getEntityManager();
        if (federated) {
            ensureFederatedUser(em, userId);
        }
        UserProvider users = session.users();
        long now = Time.currentTimeMillis();

        Map<String, VerifiableCredentialSnapshot> wanted = byId(wantedCredentials, VerifiableCredentialSnapshot::id);
        if (credentials != null) {
            vc.verifiableCredentials(storage, userId).stream()
                    .filter(present -> !wanted.containsKey(present.id()))
                    .forEach(present -> vc.removeVerifiableCredential(users, userId, present.clientScopeId()));
        }
        Map<String, IssuedVerifiableCredentialSnapshot> wantedIssued = issued == null ? Map.of()
                : byId(issued.stream().filter(each -> each.expiresAt() == null || each.expiresAt() >= now).toList(),
                        IssuedVerifiableCredentialSnapshot::id);
        if (issued != null) {
            vc.issuedVerifiableCredentials(storage, userId).stream()
                    .filter(present -> !wantedIssued.containsKey(present.id()))
                    .forEach(present -> vc.removeIssuedVerifiableCredential(users, userId, present.id()));
        }
        em.flush();

        // issued credentials reference their verifiable credential
        wanted.values().forEach(credential -> vc.put(em, realm, userId, federated, credential));
        em.flush();
        wantedIssued.values().forEach(each -> vc.put(em, realm, userId, federated, each));
        em.flush();

        vc.invalidate(users, userId);
    }

    // Keycloak's federated storage writes this row before the first row of a user without import
    private void ensureFederatedUser(EntityManager em, String userId) {
        if (em.find(FederatedUser.class, userId) == null) {
            FederatedUser row = new FederatedUser();
            row.setId(userId);
            row.setRealmId(realm.getId());
            row.setStorageProviderId(new StorageId(userId).getProviderId());
            em.persist(row);
        }
    }

    private static <T> Map<String, T> byId(List<T> items, Function<T, String> id) {
        return items.stream().collect(Collectors.toMap(id, Function.identity(), (first, second) -> second, LinkedHashMap::new));
    }

    private static boolean isEmpty(List<?> list) {
        return list == null || list.isEmpty();
    }
}
