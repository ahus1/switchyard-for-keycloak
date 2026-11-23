// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

import org.keycloak.models.AuthenticatedClientSessionModel;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.switchyard.common.SessionSync;

/**
 * A read-only view of a {@link SessionSync} that the session persister copies from, so the stored session keeps its original start time.
 */
final class DetachedUserSession implements UserSessionModel {

    private final RealmModel realm;
    private final UserModel user;
    private final SessionSync data;
    private final Map<String, String> notes;
    private final boolean offline;

    DetachedUserSession(RealmModel realm, UserModel user, SessionSync data, boolean offline) {
        this.realm = realm;
        this.user = user;
        this.data = data;
        this.offline = offline;
        this.notes = data.notes() == null ? Map.of() : Map.copyOf(data.notes());
    }

    @Override
    public String getId() {
        return data.sessionId();
    }

    @Override
    public RealmModel getRealm() {
        return realm;
    }

    @Override
    public String getBrokerSessionId() {
        return null;
    }

    @Override
    public String getBrokerUserId() {
        return null;
    }

    @Override
    public UserModel getUser() {
        return user;
    }

    @Override
    public String getLoginUsername() {
        return data.loginUsername();
    }

    @Override
    public String getIpAddress() {
        return data.ipAddress();
    }

    @Override
    public String getAuthMethod() {
        return data.authMethod();
    }

    @Override
    public boolean isRememberMe() {
        return Boolean.TRUE.equals(data.rememberMe());
    }

    @Override
    public int getStarted() {
        return data.started();
    }

    @Override
    public int getLastSessionRefresh() {
        return data.lastSessionRefresh() == null ? data.started() : data.lastSessionRefresh();
    }

    @Override
    public void setLastSessionRefresh(int seconds) {
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean isOffline() {
        return offline;
    }

    @Override
    public Map<String, AuthenticatedClientSessionModel> getAuthenticatedClientSessions() {
        return new HashMap<>();
    }

    @Override
    public void removeAuthenticatedClientSessions(Collection<String> removedClientUUIDS) {
        throw new UnsupportedOperationException();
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
    public State getState() {
        return SessionWriter.state(data);
    }

    @Override
    public void setState(State state) {
        throw new UnsupportedOperationException();
    }

    @Override
    public void restartSession(RealmModel realm, UserModel user, String loginUsername, String ipAddress, String authMethod,
            boolean rememberMe, String brokerSessionId, String brokerUserId) {
        throw new UnsupportedOperationException();
    }
}
