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

    public static BatchSummary of(UUID batchId, String realm, List<SwitchyardItem> items) {
        return new BatchSummary(batchId, realm, items.stream().map(BatchSummary::identify).toList(), resync(items));
    }

    /** The item types with their counts in order of first appearance, for example {@code USER_UPSERT=1,SESSION_SYNC=2} (R-TRC-4). */
    public static String itemCounts(List<SwitchyardItem> items) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        if (items != null) {
            items.forEach(item -> counts.merge(item.type(), 1, Integer::sum));
        }
        return counts.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).collect(Collectors.joining(","));
    }

    // R-PRX-41: only the type and the clear fields, which hold no credential material (R-CFG-4)
    private static String identify(SwitchyardItem item) {
        ClearFields c = clear(item);
        return switch (item.type()) {
            case SessionSync.TYPE -> SessionSync.TYPE + " " + c.sessionId() + offline(c.offline());
            // R-SPI-21: the user, if the source found it
            case SessionLogout.TYPE -> SessionLogout.TYPE + " " + c.sessionId() + offline(c.offline()) + (c.userId() == null ? "" : " of " + c.userId());
            case GrantRevoke.TYPE -> GrantRevoke.TYPE + " " + c.userId() + " " + c.clientId();
            case SingleUsePut.TYPE -> SingleUsePut.TYPE + " " + c.keyHash() + expiry(c.expiry());
            case SingleUseRemove.TYPE -> SingleUseRemove.TYPE + " " + c.keyHash();
            case TokenRevoke.TYPE -> TokenRevoke.TYPE + " " + c.tokenId() + expiry(c.expiry());
            case StoredEvent.TYPE, StoredAdminEvent.TYPE -> item.type() + " " + c.eventId() + " " + c.eventType() + " at " + c.time();
            default -> item.type() + " " + c.userId();
        };
    }

    // A resync sends both forms of a session, so one entry per session ID is enough.
    private static ResyncRequest resync(List<SwitchyardItem> items) {
        Set<String> users = new LinkedHashSet<>();
        Map<String, String> sessions = new LinkedHashMap<>();
        Map<String, Long> tokens = new LinkedHashMap<>();
        Map<String, StoredEventRef> events = new LinkedHashMap<>();
        Map<String, StoredEventRef> adminEvents = new LinkedHashMap<>();
        for (SwitchyardItem item : items) {
            ClearFields c = clear(item);
            switch (item.type()) {
                case SessionSync.TYPE, SessionLogout.TYPE -> sessions.merge(c.sessionId(), c.userId() == null ? "" : c.userId(), BatchSummary::known);
                case TokenRevoke.TYPE -> tokens.putIfAbsent(c.tokenId(), c.expiry());
                case StoredEvent.TYPE -> events.putIfAbsent(c.eventId(), new StoredEventRef(c.eventId(), c.time() == null ? 0 : c.time()));
                case StoredAdminEvent.TYPE -> adminEvents.putIfAbsent(c.eventId(), new StoredEventRef(c.eventId(), c.time() == null ? 0 : c.time()));
                case SingleUsePut.TYPE, SingleUseRemove.TYPE -> { }
                default -> {
                    if (c.userId() != null) {
                        users.add(c.userId());
                    }
                }
            }
        }
        return new ResyncRequest(List.copyOf(users), sessions.entrySet().stream()
                .map(e -> new ResyncRequest.Session(e.getKey(), e.getValue().isEmpty() ? null : e.getValue()))
                .toList(),
                tokens.isEmpty() ? null : tokens.entrySet().stream().map(e -> new ResyncRequest.RevokedToken(e.getKey(), e.getValue())).toList(),
                events.isEmpty() ? null : List.copyOf(events.values()), adminEvents.isEmpty() ? null : List.copyOf(adminEvents.values()));
    }

    private static ClearFields clear(SwitchyardItem item) {
        return item.clear() == null ? ClearFields.NONE : item.clear();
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
