// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e.providers;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import jakarta.persistence.EntityManager;
import jakarta.persistence.metamodel.EntityType;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.credential.CredentialModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.services.resources.admin.fgap.AdminPermissionEvaluator;

/**
 * Writes without events for an administrator who may manage users (D-118).
 */
public final class TestResource {

    /** The package of the extension's entities, which this module does not compile against. */
    private static final String STORE = "org.switchyardforkeycloak.spi.store.";

    private final KeycloakSession session;
    private final RealmModel realm;
    private final AdminPermissionEvaluator auth;

    TestResource(KeycloakSession session, RealmModel realm, AdminPermissionEvaluator auth) {
        this.session = session;
        this.realm = realm;
        this.auth = auth;
    }

    /** Sets a user attribute through the user model, which emits no event (scenario step 5). */
    @PUT
    @Path("users/{id}/attributes/{name}")
    public Response setAttribute(@PathParam("id") String id, @PathParam("name") String name, String value) {
        auth.users().requireManage();
        user(id).setSingleAttribute(name, value);
        return Response.noContent().build();
    }

    /**
     * Stores a credential through the user's credential manager, which emits no event; for a user without import it reaches federated storage.
     * The body has the {@code type}, {@code userLabel}, {@code secretData} and {@code credentialData} of the credential.
     */
    @POST
    @Path("users/{id}/credentials")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response createCredential(@PathParam("id") String id, Map<String, String> body) {
        auth.users().requireManage();
        CredentialModel credential = new CredentialModel();
        credential.setType(body.get("type"));
        credential.setUserLabel(body.get("userLabel"));
        credential.setSecretData(body.get("secretData"));
        credential.setCredentialData(body.get("credentialData"));
        credential.setCreatedDate(System.currentTimeMillis());
        return Response.ok(Map.of("id", user(id).credentialManager().createStoredCredential(credential).getId())).build();
    }

    /**
     * Adds a verifiable credential through {@code session.users()} (Keycloak 26.7 and later, by reflection, as this module compiles against
     * 26.6). The body has the {@code clientScopeId} and the {@code userAttributes} of the credential.
     */
    @POST
    @Path("users/{id}/verifiable-credentials")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response addVerifiableCredential(@PathParam("id") String id, Map<String, Object> body) throws ReflectiveOperationException {
        auth.users().requireManage();
        Class<?> type = Class.forName("org.keycloak.models.UserVerifiableCredentialModel");
        Object model = type.getConstructor(String.class, String.class).newInstance(null, body.get("clientScopeId"));
        type.getMethod("setUserAttributes", Map.class).invoke(model, body.get("userAttributes"));
        Object added = session.users().getClass().getMethod("addVerifiableCredential", String.class, type).invoke(session.users(), user(id).getId(), model);
        return Response.ok(Map.of("id", type.getMethod("getId").invoke(added))).build();
    }

    /**
     * Adds an issued credential through {@code session.users()}, by reflection as above.
     * The body has the {@code verifiableCredentialId}, the internal {@code clientId} and {@code expiresAt} in epoch milliseconds.
     */
    @POST
    @Path("users/{id}/issued-verifiable-credentials")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response addIssuedVerifiableCredential(@PathParam("id") String id, Map<String, Object> body) throws ReflectiveOperationException {
        auth.users().requireManage();
        Class<?> type = Class.forName("org.keycloak.models.IssuedVerifiableCredentialModel");
        Object model = type.getConstructor(String.class, String.class, String.class)
                .newInstance(user(id).getId(), body.get("verifiableCredentialId"), body.get("clientId"));
        type.getMethod("setIssuedAt", Long.class).invoke(model, System.currentTimeMillis());
        type.getMethod("setExpiresAt", Long.class).invoke(model, body.get("expiresAt") == null ? null : ((Number) body.get("expiresAt")).longValue());
        Object added = session.users().getClass().getMethod("addIssuedVerifiableCredential", type).invoke(session.users(), model);
        return Response.ok(Map.of("id", type.getMethod("getId").invoke(added))).build();
    }

    /** Removes an issued credential by its ID alone, which names no user, through {@code session.users()}, by reflection as above. */
    @DELETE
    @Path("issued-verifiable-credentials/{id}")
    public Response removeIssuedVerifiableCredential(@PathParam("id") String id) throws ReflectiveOperationException {
        auth.users().requireManage();
        boolean removed = (boolean) session.users().getClass().getMethod("removeIssuedVerifiableCredential", String.class).invoke(session.users(), id);
        return removed ? Response.noContent().build() : Response.status(Response.Status.NOT_FOUND).build();
    }

    /** Loads and counts the rows of each Switchyard entity that Keycloak's persistence unit maps, which proves the entities are discovered and read their tables. */
    @GET
    @Path("schema")
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Long> schema() {
        auth.realm().requireManageRealm();
        EntityManager em = entityManager();
        Map<String, Long> rows = new TreeMap<>();
        for (EntityType<?> type : em.getMetamodel().getEntities()) {
            if (type.getJavaType().getName().startsWith(STORE)) {
                rows.put(type.getName(), (long) em.createQuery("SELECT e FROM " + type.getName() + " e").getResultList().size());
            }
        }
        return rows;
    }

    /** Stores the body's {@code text} as a sealed item of an obligation, reads it back from the database and removes it again. */
    @POST
    @Path("schema/round-trip")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, String> roundTrip(Map<String, String> body) throws ReflectiveOperationException {
        auth.realm().requireManageRealm();
        EntityManager em = entityManager();
        Class<?> type = Class.forName(STORE + "SwitchyardObligationEntity");
        Object obligation = type.getConstructor().newInstance();
        String id = UUID.randomUUID().toString();
        set(obligation, "setObligationId", id);
        set(obligation, "setSourceCluster", "BLUE");
        set(obligation, "setEpoch", UUID.randomUUID().toString());
        set(obligation, "setRealmId", realm.getId());
        set(obligation, "setGroupId", UUID.randomUUID().toString());
        set(obligation, "setGroupPosition", 0);
        set(obligation, "setBucket", (short) 0);
        set(obligation, "setKind", "probe");
        set(obligation, "setSealedItem", body.get("text"));
        set(obligation, "setCreatedAt", System.currentTimeMillis());
        em.persist(obligation);
        em.flush();
        em.clear();
        Object read = em.find(type, id);
        em.remove(read);
        return Map.of("text", (String) type.getMethod("getSealedItem").invoke(read));
    }

    private EntityManager entityManager() {
        return session.getProvider(JpaConnectionProvider.class).getEntityManager();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void set(Object target, String setter, Object value) throws ReflectiveOperationException {
        Method method = Arrays.stream(target.getClass().getMethods()).filter(m -> m.getName().equals(setter)).findFirst().orElseThrow();
        Class<?> parameter = method.getParameterTypes()[0];
        method.invoke(target, parameter.isEnum() ? Enum.valueOf((Class<? extends Enum>) parameter, (String) value) : value);
    }

    private UserModel user(String id) {
        UserModel user = session.users().getUserById(realm, id);
        if (user == null) {
            throw new NotFoundException("no user " + id);
        }
        return user;
    }
}
