// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.outbox;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

import org.keycloak.models.KeycloakSession;
import org.keycloak.switchyard.common.OutboxEntryView;

/** What an administrator does with the node's cluster's outbox entries, each method in the session's transaction (R-APL-33). */
public interface OutboxAdministration {

    /** Whether entries are written; {@code false} on Keycloak 26.6, where the extension logs the resync body instead (R-SPI-84). */
    boolean durable();

    /** The realm's entries, oldest first, up to {@code max}, without their payloads. */
    List<OutboxEntryView> entries(KeycloakSession session, String realmId, int max);

    /**
     * Makes the realm's entries pending again, due at {@code now} and with their time restarted; {@code ids} {@code null} takes every dead
     * letter of the realm; returns the number of entries.
     */
    int requeue(KeycloakSession session, String realmId, Collection<String> ids, Instant now);

    /** Deletes the realm's entries; {@code ids} {@code null} takes every dead letter of the realm; returns the number. */
    int remove(KeycloakSession session, String realmId, Collection<String> ids);
}
