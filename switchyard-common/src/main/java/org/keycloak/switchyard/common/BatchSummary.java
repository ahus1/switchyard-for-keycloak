// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * What a log line may say about a batch: its ID, realm and item identifiers, never credential material (R-CFG-4, R-SPI-12),
 * and the resync request that covers its users, sessions, revoked tokens and stored events (R-SPI-25, R-DLV-9).
 */
public record BatchSummary(UUID batchId, String realm, List<String> items, ResyncRequest resync) {

    public static BatchSummary of(UUID batchId, String realm, List<SwitchyardPayload> payloads) {
        return new BatchSummary(batchId, realm, payloads.stream().map(BatchSummary::identify).toList(), resync(payloads));
    }

    /** The item types with their counts in order of first appearance, for example {@code USER_UPSERT=1,SESSION_SYNC=2} (R-TRC-4). */
    public static String itemCounts(List<SwitchyardPayload> payloads) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        if (payloads != null) {
            payloads.forEach(payload -> counts.merge(type(payload), 1, Integer::sum));
        }
        return counts.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).collect(Collectors.joining(","));
    }

    private static String type(SwitchyardPayload payload) {
        return switch (payload) {
            case UserUpsert u -> UserUpsert.TYPE;
            case FederatedUserUpsert u -> FederatedUserUpsert.TYPE;
            case SessionSync s -> SessionSync.TYPE;
            case SessionLogout l -> SessionLogout.TYPE;
            case UserDelete d -> UserDelete.TYPE;
            case UserLogout l -> UserLogout.TYPE;
            case UserSessions s -> UserSessions.TYPE;
            case GrantRevoke g -> GrantRevoke.TYPE;
            case SingleUsePut p -> SingleUsePut.TYPE;
            case SingleUseRemove r -> SingleUseRemove.TYPE;
            case TokenRevoke t -> TokenRevoke.TYPE;
            case StoredEvent e -> StoredEvent.TYPE;
            case StoredAdminEvent e -> StoredAdminEvent.TYPE;
        };
    }

    private static String identify(SwitchyardPayload payload) {
        return switch (payload) {
            case UserUpsert u -> "USER_UPSERT " + u.userId();
            case FederatedUserUpsert u -> "FEDERATED_USER_UPSERT " + u.userId();
            case SessionSync s -> "SESSION_SYNC " + s.sessionId() + offline(s.offline());
            // R-SPI-21: the user, if the source found it
            case SessionLogout l -> "SESSION_LOGOUT " + l.sessionId() + offline(l.offline()) + (l.userId() == null ? "" : " of " + l.userId());
            case UserDelete d -> "USER_DELETE " + d.userId();
            case UserLogout l -> "USER_LOGOUT " + l.userId();
            case UserSessions s -> "USER_SESSIONS " + s.userId();
            case GrantRevoke g -> "GRANT_REVOKE " + g.userId() + " " + g.clientId();
            // R-CFG-4: keys and notes never appear, only the hash of the key
            case SingleUsePut p -> "SINGLE_USE_PUT " + SingleUseKeys.hash(p.key()) + expiry(p.expiresAt());
            case SingleUseRemove r -> "SINGLE_USE_REMOVE " + SingleUseKeys.hash(r.key());
            case TokenRevoke t -> "TOKEN_REVOKE " + t.tokenId() + expiry(t.expiresAt());
            // R-CFG-4: neither details, IP addresses nor representations appear
            case StoredEvent e -> "STORED_EVENT " + e.event().id() + " " + e.event().type() + " at " + e.event().time();
            case StoredAdminEvent e -> "STORED_ADMIN_EVENT " + e.event().id() + " " + e.event().operationType() + " at " + e.event().time();
        };
    }

    // A resync sends both forms of a session, so one entry per session ID is enough.
    private static ResyncRequest resync(List<SwitchyardPayload> payloads) {
        Set<String> users = new LinkedHashSet<>();
        Map<String, String> sessions = new LinkedHashMap<>();
        Map<String, Long> tokens = new LinkedHashMap<>();
        Map<String, StoredEventRef> events = new LinkedHashMap<>();
        Map<String, StoredEventRef> adminEvents = new LinkedHashMap<>();
        for (SwitchyardPayload payload : payloads) {
            switch (payload) {
                case SessionSync s -> sessions.merge(s.sessionId(), s.userId() == null ? "" : s.userId(), BatchSummary::known);
                case SessionLogout l -> sessions.merge(l.sessionId(), l.userId() == null ? "" : l.userId(), BatchSummary::known);
                case TokenRevoke t -> tokens.putIfAbsent(t.tokenId(), t.expiresAt());
                case StoredEvent e -> events.putIfAbsent(e.event().id(), new StoredEventRef(e.event().id(), e.event().time()));
                case StoredAdminEvent e -> adminEvents.putIfAbsent(e.event().id(), new StoredEventRef(e.event().id(), e.event().time()));
                case SingleUsePut p -> { }
                case SingleUseRemove r -> { }
                default -> users.add(payload.userId());
            }
        }
        return new ResyncRequest(List.copyOf(users), sessions.entrySet().stream()
                .map(e -> new ResyncRequest.Session(e.getKey(), e.getValue().isEmpty() ? null : e.getValue()))
                .toList(),
                tokens.isEmpty() ? null : tokens.entrySet().stream().map(e -> new ResyncRequest.RevokedToken(e.getKey(), e.getValue())).toList(),
                events.isEmpty() ? null : List.copyOf(events.values()), adminEvents.isEmpty() ? null : List.copyOf(adminEvents.values()));
    }

    private static String known(String first, String second) {
        return first.isEmpty() ? second : first;
    }

    private static String expiry(Long expiresAt) {
        return expiresAt == null ? "" : " expires " + expiresAt;
    }

    private static String offline(Boolean offline) {
        return Boolean.TRUE.equals(offline) ? " offline" : "";
    }

    @Override
    public String toString() {
        return "batch " + batchId + " of realm " + realm + " with " + items;
    }
}
