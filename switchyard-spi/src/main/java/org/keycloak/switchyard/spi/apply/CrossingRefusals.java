// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CrossingChange;
import org.keycloak.switchyard.common.FederatedUserUpsert;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.common.SingleUseRemove;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserUpsert;
import org.keycloak.switchyard.spi.outbox.OutboxEntries;
import org.keycloak.switchyard.spi.outbox.OwnerKeys;
import org.keycloak.switchyard.spi.store.DispatchStore;
import org.keycloak.switchyard.spi.store.DispatchStore.OwnObligation;
import org.keycloak.switchyard.spi.store.Serving;
import org.keycloak.switchyard.spi.store.StateStore;

/**
 * Which updates of a batch cross a change of the target, from the target's own obligations that their owner keys find (R-APL-40, R-APL-41,
 * R-APL-43). Only updates are refused, never ends or items that only remove or add.
 */
final class CrossingRefusals {

    /** The kinds of the target's obligations that refuse an update they cover in any state, a dead letter included (R-APL-40). */
    static final Set<String> ENDS = Set.of(SessionLogout.TYPE, UserDelete.TYPE, SingleUseRemove.TYPE);

    /** The kinds of the serving target's obligations that refuse an update of the same entity unless a dead letter (R-APL-41). */
    static final Set<String> UPDATES = Set.of(UserUpsert.TYPE, FederatedUserUpsert.TYPE, SessionSync.TYPE, SingleUsePut.TYPE);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Updates of the batch that cross changes of this cluster; thrown in the apply's transaction, it rolls the attempt back. */
    static final class Refused extends RuntimeException {
        private final transient List<CrossingChange> changes;

        Refused(List<CrossingChange> changes) {
            super(null, null, false, false);
            this.changes = List.copyOf(changes);
        }

        List<CrossingChange> changes() {
            return changes;
        }
    }

    private CrossingRefusals() {
    }

    /**
     * Refuses the batch if an update at {@code positions} crosses a change of this cluster, with one join of the updates' owner keys under the
     * guard's locks and a lookup of the attempt's listed obligations, before any receipt or effect (D-388).
     *
     * @throws Refused naming the refused updates and what refuses them
     */
    static void check(EntityManager em, ClusterName local, String realmId, SwitchyardBatch batch, List<SwitchyardItem> sealed,
            List<SwitchyardPayload> items, Set<Integer> positions) {
        Set<String> owners = ownerKeys(items, positions);
        Set<String> updates = updateObligations(items, sealed, positions);
        if (owners.isEmpty() && updates.isEmpty()) {
            return;
        }
        boolean serving = Serving.serves(StateStore.read(em).orElse(null), local);
        List<OwnObligation> own = DispatchStore.ownObligations(em, local, batch.recordingEpoch(), owners, kinds(serving));
        Map<String, String> listed = DispatchStore.listedAttempts(em, local, batch.recordingEpoch(), realmId,
                batch.attemptId() == null ? null : batch.attemptId().toString(), updates);
        List<CrossingChange> refused = refusals(items, sealed, positions, own, listed, serving);
        if (!refused.isEmpty()) {
            throw new Refused(refused);
        }
    }

    /** The kinds to look up: the ends, and while the target serves also its updates. */
    static Set<String> kinds(boolean serving) {
        if (!serving) {
            return ENDS;
        }
        Set<String> kinds = new TreeSet<>(ENDS);
        kinds.addAll(UPDATES);
        return kinds;
    }

    /** The owner keys of the updates at {@code positions}: an update's entity, and for a session also its user, whose deletion covers it. */
    static Set<String> ownerKeys(List<SwitchyardPayload> items, Collection<Integer> positions) {
        Set<String> keys = new TreeSet<>();
        for (int i : positions) {
            switch (items.get(i)) {
                case UserUpsert upsert -> keys.add(OwnerKeys.user(upsert.userId()));
                case FederatedUserUpsert upsert -> keys.add(OwnerKeys.user(upsert.userId()));
                case SessionSync sync -> {
                    keys.add(OwnerKeys.session(sync.sessionId()));
                    if (sync.userId() != null) {
                        keys.add(OwnerKeys.user(sync.userId()));
                    }
                }
                case SingleUsePut put -> keys.add(OwnerKeys.singleUse(put.key()));
                default -> {
                }
            }
        }
        return keys;
    }

    /** The obligation IDs of the updates at {@code positions}, whose copies of a listed attempt are refused. */
    static Set<String> updateObligations(List<SwitchyardPayload> items, List<SwitchyardItem> sealed, Collection<Integer> positions) {
        Set<String> ids = new TreeSet<>();
        for (int i : positions) {
            if (UPDATES.contains(SwitchyardItem.typeOf(items.get(i)))) {
                ids.add(sealed.get(i).obligationId());
            }
        }
        return ids;
    }

    /**
     * The refused updates among {@code positions}, in batch order, each with what refuses it: the target's ends that cover it before its own
     * updates of the same entity, and those before a listed attempt.
     *
     * @param own     the target's obligations that the updates' owner keys find
     * @param listed  the listed obligations of the batch's attempt, each with the confirmed item that lists it
     * @param serving whether the target is the serving cluster
     */
    static List<CrossingChange> refusals(List<SwitchyardPayload> items, List<SwitchyardItem> sealed, Collection<Integer> positions,
            List<OwnObligation> own, Map<String, String> listed, boolean serving) {
        List<CrossingChange> refusals = new ArrayList<>();
        for (int i : new TreeSet<>(positions)) {
            SwitchyardPayload item = items.get(i);
            if (!UPDATES.contains(SwitchyardItem.typeOf(item))) {
                continue;
            }
            String obligationId = sealed.get(i).obligationId();
            Set<String> ends = new TreeSet<>();
            Set<String> updates = new TreeSet<>();
            for (OwnObligation obligation : own) {
                if (ENDS.contains(obligation.kind()) && covers(obligation, item)) {
                    ends.add(obligation.obligationId());
                } else if (serving && !obligation.deadLetter() && UPDATES.contains(obligation.kind()) && same(obligation, item)) {
                    updates.add(obligation.obligationId());
                }
            }
            if (!ends.isEmpty()) {
                refusals.add(new CrossingChange(obligationId, List.copyOf(ends), null, CrossingChange.Reason.END));
            } else if (!updates.isEmpty()) {
                refusals.add(new CrossingChange(obligationId, List.copyOf(updates), null, CrossingChange.Reason.SERVING));
            } else if (listed.containsKey(obligationId)) {
                refusals.add(new CrossingChange(obligationId, List.of(), listed.get(obligationId), CrossingChange.Reason.LISTED));
            }
        }
        return refusals;
    }

    // a SESSION_LOGOUT covers its session in its form, a USER_DELETE the user and its sessions, a SINGLE_USE_REMOVE its key
    private static boolean covers(OwnObligation end, SwitchyardPayload item) {
        return switch (end.kind()) {
            case UserDelete.TYPE -> end.ownerKey().equals(userKey(item));
            case SessionLogout.TYPE -> item instanceof SessionSync sync && end.ownerKey().equals(OwnerKeys.session(sync.sessionId()))
                    && sameForm(end, sync);
            case SingleUseRemove.TYPE -> item instanceof SingleUsePut put && end.ownerKey().equals(OwnerKeys.singleUse(put.key()));
            default -> false;
        };
    }

    private static boolean same(OwnObligation update, SwitchyardPayload item) {
        return switch (item) {
            case UserUpsert upsert -> isUser(update.kind()) && update.ownerKey().equals(OwnerKeys.user(upsert.userId()));
            case FederatedUserUpsert upsert -> isUser(update.kind()) && update.ownerKey().equals(OwnerKeys.user(upsert.userId()));
            case SessionSync sync -> SessionSync.TYPE.equals(update.kind()) && update.ownerKey().equals(OwnerKeys.session(sync.sessionId()))
                    && sameForm(update, sync);
            case SingleUsePut put -> SingleUsePut.TYPE.equals(update.kind()) && update.ownerKey().equals(OwnerKeys.singleUse(put.key()));
            default -> false;
        };
    }

    private static boolean isUser(String kind) {
        return UserUpsert.TYPE.equals(kind) || FederatedUserUpsert.TYPE.equals(kind);
    }

    private static String userKey(SwitchyardPayload item) {
        return item.userId() == null ? null : OwnerKeys.user(item.userId());
    }

    // R-APL-13: the online and the offline session with the same ID are different entities; an unreadable form counts as the same, so it refuses
    private static boolean sameForm(OwnObligation obligation, SessionSync sync) {
        Boolean offline = offline(obligation);
        return offline == null || offline == Boolean.TRUE.equals(sync.offline());
    }

    private static Boolean offline(OwnObligation obligation) {
        if (obligation.sealedItem() == null) {
            return null;
        }
        try {
            if (SessionSync.TYPE.equals(obligation.kind())) {
                return Boolean.TRUE.equals(OutboxEntries.snapshot(obligation.sealedItem()).offline());
            }
            SwitchyardItem sealed = MAPPER.readValue(obligation.sealedItem(), SwitchyardItem.class);
            return sealed.clear() == null ? null : Boolean.TRUE.equals(sealed.clear().offline());
        } catch (JsonProcessingException | IllegalArgumentException e) {
            return null;
        }
    }
}
