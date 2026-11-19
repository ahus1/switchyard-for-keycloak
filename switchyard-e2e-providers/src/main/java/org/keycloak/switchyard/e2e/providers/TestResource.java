// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e.providers;

import java.util.Map;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import org.keycloak.credential.CredentialModel;

import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.services.resources.admin.fgap.AdminPermissionEvaluator;

/**
 * Writes without events for an administrator who may manage users (D-118).
 */
public final class TestResource {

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

    private UserModel user(String id) {
        UserModel user = session.users().getUserById(realm, id);
        if (user == null) {
            throw new NotFoundException("no user " + id);
        }
        return user;
    }
}
