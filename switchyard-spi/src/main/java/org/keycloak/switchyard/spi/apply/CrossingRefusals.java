// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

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
public final class CrossingRefusals {

    /** The kinds of the target's obligations that refuse an update they cover in any state, a dead letter included (R-APL-40). */
    static final Set<String> ENDS = Set.of(SessionLogout.TYPE, UserDelete.TYPE, SingleUseRemove.TYPE);

    /** The kinds of the serving target's obligations that refuse an update of the same entity unless a dead letter (R-APL-41). */
    public static final Set<String> UPDATES = Set.of(UserUpsert.TYPE, FederatedUserUpsert.TYPE, SessionSync.TYPE, SingleUsePut.TYPE);

    /** The kinds of the updates that a source records as snapshots, read again when sent (R-SPI-114). */
    static final Set<String> SNAPSHOTS = Set.of(UserUpsert.TYPE, FederatedUserUpsert.TYPE, SessionSync.TYPE);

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

    /** The owner keys that find the target's obligations an item may replace: the entity of an update, and what an end covers (R-APL-42). */
    public static Set<String> replacedKeys(SwitchyardPayload item) {
        String key = switch (item) {
            case UserUpsert upsert -> upsert.userId() == null ? null : OwnerKeys.user(upsert.userId());
            case FederatedUserUpsert upsert -> upsert.userId() == null ? null : OwnerKeys.user(upsert.userId());
            case SessionSync sync -> sync.sessionId() == null ? null : OwnerKeys.session(sync.sessionId());
            case SingleUsePut put -> put.key() == null ? null : OwnerKeys.singleUse(put.key());
            case UserDelete delete -> delete.userId() == null ? null : OwnerKeys.user(delete.userId());
            case SessionLogout logout -> logout.sessionId() == null ? null : OwnerKeys.session(logout.sessionId());
            case SingleUseRemove remove -> remove.key() == null ? null : OwnerKeys.singleUse(remove.key());
            default -> null;
        };
        return key == null ? Set.of() : Set.of(key);
    }

    /**
     * Whether the item replaces the target's obligation: an upsert of a user the user's upserts, a {@code SESSION_SYNC} the syncs of its session
     * in its form, a {@code SINGLE_USE_PUT} the puts of its key, and an end the updates of what it covers; nothing replaces an end (R-APL-42).
     */
    public static boolean replaces(SwitchyardPayload item, OwnObligation obligation) {
        if (!UPDATES.contains(obligation.kind())) {
            return false;
        }
        return switch (item) {
            case UserDelete delete -> delete.userId() != null && obligation.ownerKey().equals(OwnerKeys.user(delete.userId()))
                    && (isUser(obligation.kind()) || SessionSync.TYPE.equals(obligation.kind()));
            case SessionLogout logout -> SessionSync.TYPE.equals(obligation.kind()) && logout.sessionId() != null
                    && obligation.ownerKey().equals(OwnerKeys.session(logout.sessionId())) && sameForm(obligation, Boolean.TRUE.equals(logout.offline()));
            case SingleUseRemove remove -> SingleUsePut.TYPE.equals(obligation.kind()) && remove.key() != null
                    && obligation.ownerKey().equals(OwnerKeys.singleUse(remove.key()));
            default -> same(obligation, item);
        };
    }

    /**
     * Whether a snapshot that a recording transaction records replaces the cluster's earlier obligation: a user's snapshot of either kind the
     * user's upserts of either kind, which the send reads again (A-106), and a session's snapshot the syncs of its session in its form; an
     * obligation whose form cannot be read is kept, as settling errs on sending (D-403).
     */
    static boolean replacesAtRecording(DispatchStore.NewObligation update, OwnObligation obligation) {
        if (!obligation.ownerKey().equals(update.ownerKey())) {
            return false;
        }
        if (isUser(update.kind())) {
            return isUser(obligation.kind());
        }
        if (SessionSync.TYPE.equals(update.kind()) && SessionSync.TYPE.equals(obligation.kind())) {
            Boolean form = offline(obligation);
            return form != null && form.equals(OutboxEntries.offline(update.kind(), update.sealedItem()));
        }
        return false;
    }

    // a SESSION_LOGOUT covers its session in its form, a USER_DELETE the user and its sessions, a SINGLE_USE_REMOVE its key
    private static boolean covers(OwnObligation end, SwitchyardPayload item) {
        return switch (end.kind()) {
            case UserDelete.TYPE -> end.ownerKey().equals(userKey(item));
            case SessionLogout.TYPE -> item instanceof SessionSync sync && end.ownerKey().equals(OwnerKeys.session(sync.sessionId()))
                    && sameForm(end, Boolean.TRUE.equals(sync.offline()));
            case SingleUseRemove.TYPE -> item instanceof SingleUsePut put && end.ownerKey().equals(OwnerKeys.singleUse(put.key()));
            default -> false;
        };
    }

    private static boolean same(OwnObligation update, SwitchyardPayload item) {
        return switch (item) {
            case UserUpsert upsert -> isUser(update.kind()) && update.ownerKey().equals(OwnerKeys.user(upsert.userId()));
            case FederatedUserUpsert upsert -> isUser(update.kind()) && update.ownerKey().equals(OwnerKeys.user(upsert.userId()));
            case SessionSync sync -> SessionSync.TYPE.equals(update.kind()) && update.ownerKey().equals(OwnerKeys.session(sync.sessionId()))
                    && sameForm(update, Boolean.TRUE.equals(sync.offline()));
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
    private static boolean sameForm(OwnObligation obligation, boolean offline) {
        Boolean form = offline(obligation);
        return form == null || form == offline;
    }

    private static Boolean offline(OwnObligation obligation) {
        return OutboxEntries.offline(obligation.kind(), obligation.sealedItem());
    }
}
