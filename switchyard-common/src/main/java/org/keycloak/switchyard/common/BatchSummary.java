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
 * and the users, sessions and source outbox entries its items affect, so an operator finds the entries in the source's outbox (R-LOG-13, R-LOG-14).
 *
 * @param users    the users that the items name, the owners of sessions included
 * @param sessions the sessions that the items name
 * @param entries  the obligation IDs of the items, which the source's outbox administration lists and takes (R-APL-33); none for a resync
 */
public record BatchSummary(UUID batchId, String realm, List<String> items, List<String> users, List<String> sessions, List<String> entries) {

    public static BatchSummary of(UUID batchId, String realm, List<SwitchyardItem> items) {
        Set<String> users = new LinkedHashSet<>();
        Set<String> sessions = new LinkedHashSet<>();
        Set<String> entries = new LinkedHashSet<>();
        for (SwitchyardItem item : items) {
            ClearFields c = clear(item);
            if (c.userId() != null) {
                users.add(c.userId());
            }
            if (c.sessionId() != null) {
                sessions.add(c.sessionId());
            }
            if (item.obligationId() != null) {
                entries.add(item.obligationId());
            }
        }
        return new BatchSummary(batchId, realm, items.stream().map(BatchSummary::identify).toList(), List.copyOf(users), List.copyOf(sessions),
                List.copyOf(entries));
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

    private static ClearFields clear(SwitchyardItem item) {
        return item.clear() == null ? ClearFields.NONE : item.clear();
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
