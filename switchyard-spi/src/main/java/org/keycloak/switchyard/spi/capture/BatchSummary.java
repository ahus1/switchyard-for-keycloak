// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.keycloak.switchyard.common.GrantRevoke;
import org.keycloak.switchyard.common.ResyncRequest;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserLogout;
import org.keycloak.switchyard.common.UserUpsert;

/**
 * What a log line may say about a batch: its ID, realm and item identifiers, never credential material (R-CFG-4, R-SPI-12),
 * and the resync request that covers its users and sessions (R-SPI-25).
 */
record BatchSummary(UUID batchId, String realm, List<String> items, ResyncRequest resync) {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    static BatchSummary of(UUID batchId, String realm, List<SwitchyardPayload> payloads) {
        return new BatchSummary(batchId, realm, payloads.stream().map(BatchSummary::identify).toList(), resync(payloads));
    }

    private static String identify(SwitchyardPayload payload) {
        return switch (payload) {
            case UserUpsert u -> "USER_UPSERT " + u.userId();
            case SessionSync s -> "SESSION_SYNC " + s.sessionId() + offline(s.offline());
            // R-SPI-21: the user, if the source found it
            case SessionLogout l -> "SESSION_LOGOUT " + l.sessionId() + offline(l.offline()) + (l.userId() == null ? "" : " of " + l.userId());
            case UserDelete d -> "USER_DELETE " + d.userId();
            case UserLogout l -> "USER_LOGOUT " + l.userId();
            case GrantRevoke g -> "GRANT_REVOKE " + g.userId() + " " + g.clientId();
        };
    }

    // A resync sends both forms of a session, so one entry per session ID is enough.
    private static ResyncRequest resync(List<SwitchyardPayload> payloads) {
        Set<String> users = new LinkedHashSet<>();
        Map<String, String> sessions = new LinkedHashMap<>();
        for (SwitchyardPayload payload : payloads) {
            switch (payload) {
                case SessionSync s -> sessions.merge(s.sessionId(), s.userId() == null ? "" : s.userId(), BatchSummary::known);
                case SessionLogout l -> sessions.merge(l.sessionId(), l.userId() == null ? "" : l.userId(), BatchSummary::known);
                default -> users.add(payload.userId());
            }
        }
        return new ResyncRequest(List.copyOf(users), sessions.entrySet().stream()
                .map(e -> new ResyncRequest.Session(e.getKey(), e.getValue().isEmpty() ? null : e.getValue()))
                .toList());
    }

    private static String known(String first, String second) {
        return first.isEmpty() ? second : first;
    }

    String resyncBody() {
        try {
            return MAPPER.writeValueAsString(resync);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String offline(Boolean offline) {
        return Boolean.TRUE.equals(offline) ? " offline" : "";
    }

    @Override
    public String toString() {
        return "batch " + batchId + " of realm " + realm + " with " + items;
    }
}
