// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.user;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import jakarta.persistence.EntityManager;
import org.jboss.logging.Logger;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserProvider;
import org.keycloak.models.jpa.entities.UserEntity;
import org.keycloak.storage.StorageId;
import org.keycloak.storage.federated.UserFederatedStorageProvider;
import org.keycloak.switchyard.common.IssuedVerifiableCredentialSnapshot;
import org.keycloak.switchyard.common.VerifiableCredentialSnapshot;
import org.keycloak.util.JsonSerialization;

/**
 * Reaches the verifiable credentials of Keycloak 26.7 and later by reflection, as the SPI compiles against 26.6, which has neither
 * their methods nor their entities (D-113).
 * <p>
 * The methods and entities are resolved once; on a version without them, or if one of them has changed, verifiable credentials count as not
 * stored (R-SPI-68, R-APL-27).
 */
public final class VerifiableCredentials {

    private static final Logger LOG = Logger.getLogger(VerifiableCredentials.class);

    /** The client scope ID of a removal that finds nothing and only invalidates the cached verifiable credentials of the user. */
    private static final String NO_CLIENT_SCOPE = "switchyard-cache-invalidation";

    private static volatile VerifiableCredentials instance;

    private final Api api;

    private VerifiableCredentials(Api api) {
        this.api = api;
    }

    /** The verifiable credentials of the running Keycloak version, resolved on the first call. */
    public static VerifiableCredentials get() {
        VerifiableCredentials current = instance;
        if (current == null) {
            synchronized (VerifiableCredentials.class) {
                current = instance;
                if (current == null) {
                    current = new VerifiableCredentials(resolve(UserProvider.class.getClassLoader()));
                    instance = current;
                }
            }
        }
        return current;
    }

    private static Api resolve(ClassLoader loader) {
        try {
            Class.forName("org.keycloak.models.UserVerifiableCredentialModel", false, loader);
        } catch (ClassNotFoundException e) {
            LOG.debug("This Keycloak version does not store verifiable credentials");
            return null;
        }
        try {
            return new Api(loader);
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOG.errorf("Switchyard cannot reach the verifiable credentials of this Keycloak version, so it neither sends nor applies them: %s; check that the Keycloak version is supported and report it", e);
            return null;
        }
    }

    /** Whether this Keycloak version stores verifiable credentials and Switchyard reaches them. */
    public boolean stored() {
        return api != null;
    }

    /**
     * The user's verifiable credentials in the given user provider or federated storage, or {@code null} if they are not stored.
     */
    public List<VerifiableCredentialSnapshot> verifiableCredentials(Object storage, String userId) {
        if (api == null) {
            return null;
        }
        Method method = storage instanceof UserProvider ? api.providerCredentials : api.federatedCredentials;
        return stream(method, storage, userId).map(model -> new VerifiableCredentialSnapshot(
                (String) api.credential.get(model, "getId"),
                (String) api.credential.get(model, "getClientScopeId"),
                (String) api.credential.get(model, "getRevision"),
                (Long) api.credential.get(model, "getCreatedDate"),
                (Long) api.credential.get(model, "getUpdatedDate"),
                attributes(api.credential.get(model, "getUserAttributes")))).toList();
    }

    /**
     * The credentials issued from the user's verifiable credentials in the given user provider or federated storage, or {@code null} if they
     * are not stored.
     */
    public List<IssuedVerifiableCredentialSnapshot> issuedVerifiableCredentials(Object storage, String userId) {
        if (api == null) {
            return null;
        }
        Method method = storage instanceof UserProvider ? api.providerIssued : api.federatedIssued;
        return stream(method, storage, userId).map(model -> new IssuedVerifiableCredentialSnapshot(
                (String) api.issued.get(model, "getId"),
                (String) api.issued.get(model, "getVerifiableCredentialId"),
                (String) api.issued.get(model, "getClientId"),
                (String) api.issued.get(model, "getRevision"),
                (Long) api.issued.get(model, "getIssuedAt"),
                (Long) api.issued.get(model, "getExpiresAt"))).toList();
    }

    /**
     * The user of an issued credential in the table of the user provider or of federated storage, or {@code null} if there is none, read
     * before {@code removeIssuedVerifiableCredential(credentialId)} removes it (D-113).
     */
    public String issuedCredentialOwner(EntityManager em, String issuedCredentialId, boolean federated) {
        if (api == null || issuedCredentialId == null) {
            return null;
        }
        String query = federated
                ? "select vc.userId from " + api.federatedIssuedEntity.type.getSimpleName() + " vc where vc.id = :id"
                : "select vc.user.id from " + api.issuedEntity.type.getSimpleName() + " vc where vc.id = :id";
        return em.createQuery(query, String.class).setParameter("id", issuedCredentialId).getResultStream().findFirst().orElse(null);
    }

    /** Removes the user's verifiable credential for the client scope, with the credentials issued from it, through {@code session.users()}. */
    public void removeVerifiableCredential(UserProvider users, String userId, String clientScopeId) {
        invoke(api.removeCredential, users, userId, clientScopeId);
    }

    /** Removes the user's issued credential through {@code session.users()}. */
    public void removeIssuedVerifiableCredential(UserProvider users, String userId, String issuedCredentialId) {
        invoke(api.removeIssued, users, userId, issuedCredentialId);
    }

    /** Invalidates the user's cached verifiable credentials on every node with a removal through {@code session.users()} that finds nothing. */
    public void invalidate(UserProvider users, String userId) {
        invoke(api.removeCredential, users, userId, NO_CLIENT_SCOPE);
    }

    /** Creates the verifiable credential with its ID, or sets the fields of the one with that ID. */
    public void put(EntityManager em, RealmModel realm, String userId, boolean federated, VerifiableCredentialSnapshot snapshot) {
        Entity entity = federated ? api.federatedCredentialEntity : api.credentialEntity;
        Object row = em.find(entity.type, snapshot.id());
        boolean created = row == null;
        if (created) {
            row = entity.create(em, realm, userId, snapshot.id(), federated);
        }
        entity.set(row, "setClientScopeId", snapshot.clientScopeId());
        entity.set(row, "setRevision", snapshot.revision());
        entity.set(row, "setCreatedDate", snapshot.createdDate());
        entity.set(row, "setUpdatedDate", snapshot.updatedDate());
        entity.set(row, "setUserAttributes", json(snapshot.userAttributes()));
        if (created) {
            em.persist(row);
        }
    }

    /** Creates the issued credential with its ID, or sets the fields of the one with that ID. */
    public void put(EntityManager em, RealmModel realm, String userId, boolean federated, IssuedVerifiableCredentialSnapshot snapshot) {
        Entity entity = federated ? api.federatedIssuedEntity : api.issuedEntity;
        Object row = em.find(entity.type, snapshot.id());
        boolean created = row == null;
        if (created) {
            row = entity.create(em, realm, userId, snapshot.id(), federated);
        }
        entity.set(row, "setVerifiableCredentialId", snapshot.verifiableCredentialId());
        entity.set(row, "setClientId", snapshot.clientId());
        entity.set(row, "setRevision", snapshot.revision());
        entity.set(row, "setIssuedAt", snapshot.issuedAt());
        entity.set(row, "setExpiresAt", snapshot.expiresAt());
        if (created) {
            em.persist(row);
        }
    }

    private static Stream<?> stream(Method method, Object target, String userId) {
        return (Stream<?>) invoke(method, target, userId);
    }

    private static Object invoke(Method method, Object target, Object... args) {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause() instanceof RuntimeException runtime ? runtime : new IllegalStateException(e.getCause());
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, List<String>> attributes(Object value) {
        if (value == null) {
            return null;
        }
        Map<String, List<String>> copy = new HashMap<>();
        ((Map<String, List<String>>) value).forEach((name, values) -> copy.put(name, values == null ? null : List.copyOf(values)));
        return copy;
    }

    private static String json(Map<String, List<String>> attributes) {
        if (attributes == null) {
            return null;
        }
        try {
            return JsonSerialization.writeValueAsString(attributes);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The getters of a model class by name. */
    private record Model(Map<String, Method> getters) {

        static Model of(ClassLoader loader, String name, String... getters) throws ReflectiveOperationException {
            Class<?> type = Class.forName(name, false, loader);
            Map<String, Method> methods = new HashMap<>();
            for (String getter : getters) {
                methods.put(getter, type.getMethod(getter));
            }
            return new Model(methods);
        }

        Object get(Object model, String getter) {
            return invoke(getters.get(getter), model);
        }
    }

    /** An entity class with the setters the apply needs. */
    private record Entity(Class<?> type, Constructor<?> constructor, Map<String, Method> setters) {

        static Entity of(ClassLoader loader, String name, String... setters) throws ReflectiveOperationException {
            Class<?> type = Class.forName(name, false, loader);
            Map<String, Method> methods = new HashMap<>();
            for (String setter : setters) {
                Method found = null;
                for (Method method : type.getMethods()) {
                    if (method.getName().equals(setter) && method.getParameterCount() == 1) {
                        found = method;
                    }
                }
                if (found == null) {
                    throw new NoSuchMethodException(name + "." + setter);
                }
                methods.put(setter, found);
            }
            return new Entity(type, type.getConstructor(), methods);
        }

        Object create(EntityManager em, RealmModel realm, String userId, String id, boolean federated) {
            Object row;
            try {
                row = constructor.newInstance();
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
            set(row, "setId", id);
            if (federated) {
                set(row, "setUserId", userId);
                set(row, "setRealmId", realm.getId());
                set(row, "setStorageProviderId", new StorageId(userId).getProviderId());
            } else {
                set(row, "setUser", em.getReference(UserEntity.class, userId));
            }
            return row;
        }

        void set(Object row, String setter, Object value) {
            invoke(setters.get(setter), row, value);
        }
    }

    /** The methods and entities of the running Keycloak version. */
    private static final class Api {

        final Method providerCredentials;
        final Method providerIssued;
        final Method federatedCredentials;
        final Method federatedIssued;
        final Method removeCredential;
        final Method removeIssued;
        final Model credential;
        final Model issued;
        final Entity credentialEntity;
        final Entity issuedEntity;
        final Entity federatedCredentialEntity;
        final Entity federatedIssuedEntity;

        Api(ClassLoader loader) throws ReflectiveOperationException {
            providerCredentials = UserProvider.class.getMethod("getVerifiableCredentialsByUser", String.class);
            providerIssued = UserProvider.class.getMethod("getIssuedVerifiableCredentialsStreamByUser", String.class);
            federatedCredentials = UserFederatedStorageProvider.class.getMethod("getVerifiableCredentialsByUser", String.class);
            federatedIssued = UserFederatedStorageProvider.class.getMethod("getIssuedVerifiableCredentialsStreamByUser", String.class);
            removeCredential = UserProvider.class.getMethod("removeVerifiableCredential", String.class, String.class);
            removeIssued = UserProvider.class.getMethod("removeIssuedVerifiableCredential", String.class, String.class);
            credential = Model.of(loader, "org.keycloak.models.UserVerifiableCredentialModel",
                    "getId", "getClientScopeId", "getRevision", "getCreatedDate", "getUpdatedDate", "getUserAttributes");
            issued = Model.of(loader, "org.keycloak.models.IssuedVerifiableCredentialModel",
                    "getId", "getVerifiableCredentialId", "getClientId", "getRevision", "getIssuedAt", "getExpiresAt");
            credentialEntity = Entity.of(loader, "org.keycloak.models.jpa.entities.UserVerifiableCredentialEntity",
                    "setId", "setUser", "setClientScopeId", "setRevision", "setCreatedDate", "setUpdatedDate", "setUserAttributes");
            issuedEntity = Entity.of(loader, "org.keycloak.models.jpa.entities.IssuedVerifiableCredentialEntity",
                    "setId", "setUser", "setVerifiableCredentialId", "setClientId", "setRevision", "setIssuedAt", "setExpiresAt");
            federatedCredentialEntity = Entity.of(loader, "org.keycloak.storage.jpa.entity.FederatedUserVerifiableCredentialEntity",
                    "setId", "setUserId", "setRealmId", "setStorageProviderId", "setClientScopeId", "setRevision", "setCreatedDate", "setUpdatedDate",
                    "setUserAttributes");
            federatedIssuedEntity = Entity.of(loader, "org.keycloak.storage.jpa.entity.FederatedUserIssuedVerifiableCredentialEntity",
                    "setId", "setUserId", "setRealmId", "setStorageProviderId", "setVerifiableCredentialId", "setClientId", "setRevision", "setIssuedAt",
                    "setExpiresAt");
        }
    }
}
