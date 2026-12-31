// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.IntConsumer;

import jakarta.persistence.EntityManager;
import org.keycloak.switchyard.common.ApplyAnswer;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.spi.store.DispatchStore;
import org.keycloak.switchyard.spi.store.DispatchStore.NewObligation;
import org.keycloak.switchyard.spi.store.DispatchStore.OwnObligation;
import org.keycloak.switchyard.spi.store.DispatchStore.Replaceable;
import org.keycloak.switchyard.spi.store.DispatchStore.Replaced;
import org.switchyardforkeycloak.spi.store.SwitchyardReceiptListEntity;

/**
 * Settles the target's own obligations that the applied items of a batch replace, marks those with an open send, and lists their attempts
 * under each item's receipt, in the apply's transaction after the batch's effects (R-APL-42). The target's ends are never settled.
 */
public final class Settling {

    private Settling() {
    }

    /**
     * Settles or marks the obligations that the items at {@code applied} replace, makes their parked groups due, and stores and returns, per
     * item, the attempts with an open send of what it replaced; {@code replacing} learns how many obligations the items replaced.
     */
    static List<ApplyAnswer.Listing> settle(EntityManager em, ClusterName local, String realmId, SwitchyardBatch batch, List<SwitchyardItem> sealed,
            List<SwitchyardPayload> items, Collection<Integer> applied, long now, IntConsumer replacing) {
        Set<String> keys = new TreeSet<>();
        for (int i : applied) {
            keys.addAll(CrossingRefusals.replacedKeys(items.get(i)));
        }
        // R-SPI-122: an applied change of the other cluster may be what refused this cluster's parked groups of the same entities
        DispatchStore.wakeParked(em, local, batch.recordingEpoch(), realmId, keys, now);
        List<Replaceable> found = DispatchStore.replaceable(em, local, batch.recordingEpoch(), realmId, keys, CrossingRefusals.UPDATES);
        if (found.isEmpty()) {
            return List.of();
        }
        Map<Integer, Set<String>> replacedBy = new TreeMap<>();
        Map<String, Set<String>> byGroup = new TreeMap<>();
        for (int i : new TreeSet<>(applied)) {
            for (Replaceable obligation : found) {
                if (CrossingRefusals.replaces(items.get(i),
                        new OwnObligation(obligation.ownerKey(), obligation.obligationId(), obligation.kind(), obligation.sealedItem(), false))) {
                    replacedBy.computeIfAbsent(i, k -> new TreeSet<>()).add(obligation.obligationId());
                    byGroup.computeIfAbsent(obligation.groupId(), k -> new TreeSet<>()).add(obligation.obligationId());
                }
            }
        }
        if (byGroup.isEmpty()) {
            return List.of();
        }
        replacing.accept(byGroup.values().stream().mapToInt(Set::size).sum());
        Map<String, String> openAttempts = new HashMap<>();
        for (Replaced group : DispatchStore.settleReplaced(em, byGroup, now)) {
            if (group.openSend() && group.attemptId() != null) {
                group.obligationIds().forEach(id -> openAttempts.put(id, group.attemptId()));
            }
        }
        List<ApplyAnswer.Listing> listings = new ArrayList<>();
        for (Map.Entry<Integer, Set<String>> replaced : replacedBy.entrySet()) {
            Map<String, List<String>> attempts = new TreeMap<>();
            for (String obligationId : replaced.getValue()) {
                String attemptId = openAttempts.get(obligationId);
                if (attemptId != null) {
                    attempts.computeIfAbsent(attemptId, k -> new ArrayList<>()).add(obligationId);
                }
            }
            if (attempts.isEmpty()) {
                continue;
            }
            String itemObligation = sealed.get(replaced.getKey()).obligationId();
            List<ApplyAnswer.ListedAttempt> listed = new ArrayList<>();
            attempts.forEach((attemptId, obligationIds) -> {
                for (String obligationId : obligationIds) {
                    SwitchyardReceiptListEntity row = new SwitchyardReceiptListEntity();
                    row.setEpoch(batch.recordingEpoch());
                    row.setSourceCluster(batch.sourceCluster());
                    row.setRealmId(realmId);
                    row.setObligationId(itemObligation);
                    row.setAttemptId(attemptId);
                    row.setListedObligationId(obligationId);
                    em.persist(row);
                }
                listed.add(new ApplyAnswer.ListedAttempt(UUID.fromString(attemptId), obligationIds));
            });
            listings.add(new ApplyAnswer.Listing(itemObligation, listed));
        }
        em.flush();
        return listings;
    }

    /**
     * Settles or marks, in a recording transaction, the cluster's own obligations recorded before it, dead letters included, that its sealed ends
     * and {@code SINGLE_USE_PUT} items and its snapshots of users and sessions of the realm replace (R-SPI-123); call it before the transaction
     * records its own obligations. Nothing is listed: the other cluster has nothing to refuse. Returns how many obligations they replaced.
     *
     * @param items     the transaction's sealed items of the realm
     * @param snapshots the transaction's obligations of the realm; those of a user or a session replace by their kind, owner key and form
     */
    public static int atRecording(EntityManager em, ClusterName local, String epoch, String realmId, List<SwitchyardPayload> items,
            List<NewObligation> snapshots, long now) {
        List<SwitchyardPayload> replacing = items.stream()
                .filter(item -> item instanceof SingleUsePut || CrossingRefusals.ENDS.contains(SwitchyardItem.typeOf(item)))
                .toList();
        List<NewObligation> updates = snapshots.stream().filter(obligation -> CrossingRefusals.SNAPSHOTS.contains(obligation.kind())).toList();
        Set<String> keys = new TreeSet<>();
        replacing.forEach(item -> keys.addAll(CrossingRefusals.replacedKeys(item)));
        updates.forEach(update -> keys.add(update.ownerKey()));
        List<Replaceable> found = DispatchStore.replaceable(em, local, epoch, realmId, keys, CrossingRefusals.UPDATES);
        Map<String, Set<String>> byGroup = new TreeMap<>();
        for (Replaceable obligation : found) {
            OwnObligation own = new OwnObligation(obligation.ownerKey(), obligation.obligationId(), obligation.kind(), obligation.sealedItem(), false);
            if (replacing.stream().anyMatch(item -> CrossingRefusals.replaces(item, own))
                    || updates.stream().anyMatch(update -> CrossingRefusals.replacesAtRecording(update, own))) {
                byGroup.computeIfAbsent(obligation.groupId(), k -> new TreeSet<>()).add(obligation.obligationId());
            }
        }
        if (byGroup.isEmpty()) {
            return 0;
        }
        DispatchStore.settleReplaced(em, byGroup, now);
        return byGroup.values().stream().mapToInt(Set::size).sum();
    }

    /** The lists stored with the receipts of {@code obligationIds}, for the answer to a copy (R-APL-42). */
    static List<ApplyAnswer.Listing> stored(EntityManager em, SwitchyardBatch batch, String realmId, Collection<String> obligationIds) {
        if (obligationIds.isEmpty()) {
            return List.of();
        }
        Map<String, Map<String, List<String>>> byItem = new TreeMap<>();
        em.createQuery("SELECT l.obligationId, l.attemptId, l.listedObligationId FROM SwitchyardReceiptListEntity l WHERE l.epoch = :epoch"
                        + " AND l.sourceCluster = :source AND l.realmId = :realm AND l.obligationId IN :ids"
                        + " ORDER BY l.obligationId, l.attemptId, l.listedObligationId", Object[].class)
                .setParameter("epoch", batch.recordingEpoch())
                .setParameter("source", batch.sourceCluster())
                .setParameter("realm", realmId)
                .setParameter("ids", new TreeSet<>(obligationIds))
                .getResultList()
                .forEach(row -> byItem.computeIfAbsent((String) row[0], k -> new TreeMap<>()).computeIfAbsent((String) row[1], k -> new ArrayList<>())
                        .add((String) row[2]));
        List<ApplyAnswer.Listing> listings = new ArrayList<>();
        byItem.forEach((item, attempts) -> listings.add(new ApplyAnswer.Listing(item, attempts.entrySet().stream()
                .map(attempt -> new ApplyAnswer.ListedAttempt(UUID.fromString(attempt.getKey()), attempt.getValue())).toList())));
        return listings;
    }
}
