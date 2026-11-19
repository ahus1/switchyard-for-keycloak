// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e.providers;

import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Response;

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
        UserModel user = session.users().getUserById(realm, id);
        if (user == null) {
            throw new NotFoundException("no user " + id);
        }
        user.setSingleAttribute(name, value);
        return Response.noContent().build();
    }
}
