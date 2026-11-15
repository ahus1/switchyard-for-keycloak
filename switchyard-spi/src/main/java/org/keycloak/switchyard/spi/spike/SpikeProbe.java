// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.spike;

import java.util.ArrayList;
import java.util.List;

import org.jboss.logging.Logger;
import org.keycloak.events.Details;
import org.keycloak.events.Event;
import org.keycloak.events.EventType;
import org.keycloak.models.ClientModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.models.utils.KeycloakModelUtils;

/**
 * T-39 spike code, removed by T-46: checks whether the event listener provider's {@code close()} sees the state after
 * the after-rollback detach of a reused refresh token (D-44).
 * <p>
 * Enabled only with the system property {@code switchyard.spike.probe}. A {@code REFRESH_TOKEN_ERROR} leaves an entry on
 * the thread, and the next listener provider of another session that closes on that thread reads the client session in a
 * new transaction and logs a line that starts with {@code SWITCHYARD-SPIKE}.
 */
public final class SpikeProbe {

    public static final boolean ENABLED = Boolean.getBoolean("switchyard.spike.probe");

    private static final Logger LOG = Logger.getLogger(SpikeProbe.class);
    private static final ThreadLocal<List<Entry>> ENTRIES = ThreadLocal.withInitial(ArrayList::new);

    private record Entry(KeycloakSession recordedBy, String realmId, String userSessionId, String clientId, String reason) {
    }

    private SpikeProbe() {
    }

    public static void onEvent(KeycloakSession session, Event event) {
        if (!ENABLED || event.getType() != EventType.REFRESH_TOKEN_ERROR) {
            return;
        }
        String reason = event.getDetails() == null ? null : event.getDetails().get(Details.REASON);
        ENTRIES.get().add(new Entry(session, event.getRealmId(), event.getSessionId(), event.getClientId(), reason));
        LOG.infof("SWITCHYARD-SPIKE D-44 event REFRESH_TOKEN_ERROR user session %s client %s reason '%s' thread %s",
                event.getSessionId(), event.getClientId(), reason, Thread.currentThread().getName());
    }

    public static void onClose(KeycloakSession session) {
        if (!ENABLED) {
            return;
        }
        List<Entry> entries = ENTRIES.get();
        for (Entry entry : List.copyOf(entries)) {
            if (entry.recordedBy() == session) {
                continue;
            }
            entries.remove(entry);
            boolean attached = KeycloakModelUtils.runJobInTransactionWithResult(session.getKeycloakSessionFactory(), check -> {
                RealmModel realm = check.realms().getRealm(entry.realmId());
                check.getContext().setRealm(realm);
                ClientModel client = realm.getClientByClientId(entry.clientId());
                UserSessionModel userSession = check.sessions().getUserSession(realm, entry.userSessionId());
                return userSession != null && client != null && userSession.getAuthenticatedClientSessionByClient(client.getId()) != null;
            });
            LOG.infof("SWITCHYARD-SPIKE D-44 close user session %s client %s attached=%s reason '%s' thread %s",
                    entry.userSessionId(), entry.clientId(), attached, entry.reason(), Thread.currentThread().getName());
        }
    }
}
