// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.store;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

import jakarta.persistence.EntityManager;
import org.keycloak.models.KeycloakSession;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.OutboxEntryView;
import org.keycloak.switchyard.spi.outbox.OutboxAdministration;
import org.switchyardforkeycloak.spi.store.DispatchState;

/**
 * The administrator's calls on the source's recorded obligations of the current epoch (R-APL-33): a requeue or removal of an obligation takes
 * its whole group, as a group is all or nothing. The schema keeps no attempt count, so the list reports none.
 * Staged until T-432 wires it in place of {@code JpaOutbox}.
 */
public final class StoreOutboxAdministration implements OutboxAdministration {

    private final Function<KeycloakSession, EntityManager> entityManager;
    private final ClusterName source;
    private final Supplier<String> epoch;

    public StoreOutboxAdministration(Function<KeycloakSession, EntityManager> entityManager, ClusterName source, Supplier<String> epoch) {
        this.entityManager = entityManager;
        this.source = source;
        this.epoch = epoch;
    }

    @Override
    public boolean durable() {
        return true;
    }

    @Override
    public List<OutboxEntryView> entries(KeycloakSession session, String realmId, int max) {
        return DispatchStore.list(entityManager.apply(session), source, epoch.get(), realmId, max).stream()
                .map(e -> new OutboxEntryView(e.obligationId(), e.groupId(), e.realmId(), e.ownerKey(), e.kind(),
                        e.state() == DispatchState.DEAD_LETTER ? OutboxEntryView.Status.DEAD_LETTER : OutboxEntryView.Status.PENDING, 0, e.reason(),
                        e.createdAt(), e.state() == DispatchState.DEAD_LETTER ? null : e.dueAt()))
                .toList();
    }

    @Override
    public int requeue(KeycloakSession session, String realmId, Collection<String> ids, Instant now) {
        return DispatchStore.requeue(entityManager.apply(session), source, epoch.get(), realmId, ids, now.toEpochMilli());
    }

    @Override
    public int remove(KeycloakSession session, String realmId, Collection<String> ids) {
        return DispatchStore.remove(entityManager.apply(session), source, epoch.get(), realmId, ids);
    }
}
