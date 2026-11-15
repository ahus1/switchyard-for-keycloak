// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import java.util.HashMap;
import java.util.Map;

import org.keycloak.models.AuthenticatedClientSessionModel;
import org.keycloak.models.ClientModel;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.switchyard.common.ClientSessionSnapshot;

/**
 * A read-only view of a {@link ClientSessionSnapshot} that the session persister copies from, so the stored client session keeps its
 * original start time and timestamp.
 */
final class DetachedClientSession implements AuthenticatedClientSessionModel {

    private final RealmModel realm;
    private final ClientModel client;
    private final UserSessionModel userSession;
    private final ClientSessionSnapshot snapshot;
    private final Map<String, String> notes;

    DetachedClientSession(RealmModel realm, ClientModel client, UserSessionModel userSession, ClientSessionSnapshot snapshot) {
        this.realm = realm;
        this.client = client;
        this.userSession = userSession;
        this.snapshot = snapshot;
        Map<String, String> copy = snapshot.notes() == null ? new HashMap<>() : new HashMap<>(snapshot.notes());
        if (snapshot.started() != null) {
            copy.put(STARTED_AT_NOTE, String.valueOf(snapshot.started()));
        }
        this.notes = Map.copyOf(copy);
    }

    @Override
    public String getId() {
        return null;
    }

    // DV-1: deprecated for removal without replacement; approved exception
    @SuppressWarnings("removal")
    @Override
    public int getTimestamp() {
        if (snapshot.timestamp() != null) {
            return snapshot.timestamp();
        }
        return snapshot.started() == null ? userSession.getStarted() : snapshot.started();
    }

    @SuppressWarnings("removal")
    @Override
    public void setTimestamp(int timestamp) {
        throw new UnsupportedOperationException();
    }

    @Override
    public void detachFromUserSession() {
        throw new UnsupportedOperationException();
    }

    @Override
    public UserSessionModel getUserSession() {
        return userSession;
    }

    @Override
    public String getNote(String name) {
        return notes.get(name);
    }

    @Override
    public void setNote(String name, String value) {
        throw new UnsupportedOperationException();
    }

    @Override
    public void removeNote(String name) {
        throw new UnsupportedOperationException();
    }

    @Override
    public Map<String, String> getNotes() {
        return notes;
    }

    @Override
    public String getRedirectUri() {
        return snapshot.redirectUri();
    }

    @Override
    public void setRedirectUri(String uri) {
        throw new UnsupportedOperationException();
    }

    @Override
    public RealmModel getRealm() {
        return realm;
    }

    @Override
    public ClientModel getClient() {
        return client;
    }

    @Override
    public String getAction() {
        return snapshot.action();
    }

    @Override
    public void setAction(String action) {
        throw new UnsupportedOperationException();
    }

    @Override
    public String getProtocol() {
        return client.getProtocol();
    }

    @Override
    public void setProtocol(String method) {
        throw new UnsupportedOperationException();
    }
}
