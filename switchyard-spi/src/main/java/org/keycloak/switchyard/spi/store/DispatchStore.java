// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.store;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.ClusterName;
import org.switchyardforkeycloak.spi.store.Buckets;
import org.switchyardforkeycloak.spi.store.DispatchState;
import org.switchyardforkeycloak.spi.store.SwitchyardDispatchEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardObligationEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardOwnerEntity;

/**
 * Records immutable obligations with one dispatch row per scheduling group, and claims due groups for one attempt (D-364, D-365, D-366).
 * Every method runs in the caller's transaction; a claim commits its reservation before any network I/O, and never waits for a locked row.
 * A group is all or nothing: it is confirmed, retried, dead-lettered, requeued and removed as a whole, as the target applies it in one
 * transaction and its receipts make a repeated send of already applied items harmless (R-APL-38).
 * Staged next to {@code JpaOutbox} until T-432 wires it into production.
 */
public final class DispatchStore {

    private static final String LOCK_TIMEOUT = "jakarta.persistence.lock.timeout";

    /** The lock timeout that makes Hibernate skip locked rows instead of waiting, {@code FOR NO KEY UPDATE SKIP LOCKED} on PostgreSQL. */
    private static final int SKIP_LOCKED = -2;

    private static final List<DispatchState> RECLAIMABLE = List.of(DispatchState.RESERVED, DispatchState.IN_FLIGHT);

    private DispatchStore() {
    }

    /** One obligation of a new group; the owner key is its entity and the container key the user of a session, both optional. */
    public record NewObligation(String obligationId, String realmId, String kind, String ownerKey, String containerKey, String sealedItem,
            String sealedHeader) {
    }

    /** A reserved attempt: its groups in stable ID order, the owners they touch and the absolute fence before which nobody reclaims them. */
    public record Claim(String attemptId, List<String> groupIds, Set<String> owners, long fence) {
    }

    /** Why a candidate was not claimed. */
    public enum Refusal {
        /** Another transaction holds the candidate's row, or it is gone. */
        BUSY,
        /** The candidate is not due, or belongs to another source or epoch. */
        NOT_DUE,
        /** An earlier attempt on one of its owners is in flight or queued (R-SPI-76). */
        BLOCKED
    }

    /** What became of one obligation of an attempt, as the controller or a direct send reports it. */
    public record Disposition(Kind kind, long dueAt, String reason) {

        public enum Kind {
            /** Applied, or settled without an apply such as a suppressed logout. */
            RESOLVED,
            /** Failed for now: the group is pending again at {@code dueAt}. */
            RETRY,
            /** Failed permanently: the group is kept for the administrator with the reason (R-SPI-113). */
            DEAD_LETTER
        }

        public static Disposition resolved() {
            return new Disposition(Kind.RESOLVED, 0, null);
        }

        public static Disposition retry(long dueAt, String reason) {
            return new Disposition(Kind.RETRY, dueAt, reason);
        }

        public static Disposition deadLetter(String reason) {
            return new Disposition(Kind.DEAD_LETTER, 0, reason);
        }
    }

    /** An obligation as the administrator sees it, with its group but without its sealed item (R-APL-33). */
    public record Entry(String obligationId, String groupId, String realmId, String ownerKey, String kind, DispatchState state, String reason,
            long createdAt, Long dueAt) {
    }

    /** Either a claim or the reason there is none. */
    public record ClaimResult(Claim claim, Refusal refusal) {
        static ClaimResult refused(Refusal refusal) {
            return new ClaimResult(null, refusal);
        }
    }

    /**
     * Inserts the obligations of one original group, their owner relations and the group's single dispatch row, due at {@code dueAt}, in the
     * transaction of the captured change.
     */
    public static void record(EntityManager em, ClusterName source, String epoch, String groupId, List<NewObligation> obligations, long createdAt,
            long dueAt) {
        short bucket = Buckets.of(groupId);
        int position = 0;
        for (NewObligation obligation : obligations) {
            SwitchyardObligationEntity row = new SwitchyardObligationEntity();
            row.setObligationId(obligation.obligationId());
            row.setSourceCluster(source);
            row.setEpoch(epoch);
            row.setRealmId(obligation.realmId());
            row.setGroupId(groupId);
            row.setGroupPosition(position++);
            row.setBucket(bucket);
            row.setKind(obligation.kind());
            row.setOwnerKey(obligation.ownerKey());
            row.setContainerKey(obligation.containerKey());
            row.setSealedItem(obligation.sealedItem());
            row.setSealedHeader(obligation.sealedHeader());
            row.setCreatedAt(createdAt);
            em.persist(row);
            for (String owner : owners(obligation.ownerKey(), obligation.containerKey())) {
                SwitchyardOwnerEntity relation = new SwitchyardOwnerEntity();
                relation.setOwnerKey(owner);
                relation.setObligationId(obligation.obligationId());
                em.persist(relation);
            }
        }
        SwitchyardDispatchEntity dispatch = new SwitchyardDispatchEntity();
        dispatch.setGroupId(groupId);
        dispatch.setSourceCluster(source);
        dispatch.setEpoch(epoch);
        dispatch.setBucket(bucket);
        dispatch.setState(DispatchState.PENDING);
        dispatch.setDueAt(dueAt);
        em.persist(dispatch);
    }

    /**
     * Up to {@code limit} candidate groups due at {@code now}, seeking each bucket in due order from {@code startBucket} and wrapping, so that
     * rotating the start visits every bucket under sustained writes. Candidates are hints: only a claim checks them under lock.
     */
    public static List<String> due(EntityManager em, ClusterName source, String epoch, int startBucket, long now, int limit) {
        List<String> candidates = new ArrayList<>();
        for (int i = 0; i < Buckets.COUNT && candidates.size() < limit; i++) {
            short bucket = (short) Math.floorMod(startBucket + i, Buckets.COUNT);
            candidates.addAll(em.createQuery("SELECT d.groupId FROM SwitchyardDispatchEntity d WHERE d.sourceCluster = :source AND d.epoch = :epoch"
                    + " AND d.bucket = :bucket AND d.dueAt <= :now ORDER BY d.dueAt, d.groupId", String.class)
                    .setParameter("source", source)
                    .setParameter("epoch", epoch)
                    .setParameter("bucket", bucket)
                    .setParameter("now", now)
                    .setMaxResults(limit - candidates.size())
                    .getResultList());
        }
        return candidates;
    }

    /**
     * Claims the candidate with every other due group that shares an owner with it, up to {@code limit} groups, and reserves them for a fresh
     * attempt until {@code fence}. Locked rows are skipped, never waited for; a busy, undue or blocked candidate leaves the whole claim, and an
     * optional group that would block it stays behind. The caller commits the reservation before sending.
     */
    public static ClaimResult claim(EntityManager em, String candidate, ClusterName source, String epoch, long now, long fence, CaptureRoute route,
            String incarnation, int limit) {
        List<SwitchyardDispatchEntity> locked = lockDue(em, List.of(candidate), now, 1);
        if (locked.isEmpty()) {
            SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, candidate);
            return ClaimResult.refused(row == null || isDue(row, now) ? Refusal.BUSY : Refusal.NOT_DUE);
        }
        SwitchyardDispatchEntity first = locked.get(0);
        if (first.getSourceCluster() != source || !epoch.equals(first.getEpoch())) {
            return ClaimResult.refused(Refusal.NOT_DUE);
        }
        Map<String, Set<String>> owners = new TreeMap<>(ownersOf(em, List.of(candidate)));
        Set<String> blocked = blockedOwners(em, source, epoch, union(owners.values()), Set.of(candidate), now);
        if (!blocked.isEmpty()) {
            return ClaimResult.refused(Refusal.BLOCKED);
        }
        List<SwitchyardDispatchEntity> claimed = new ArrayList<>(locked);
        if (limit > 1) {
            List<String> sharing = sharingGroups(em, source, epoch, union(owners.values()), candidate);
            if (!sharing.isEmpty()) {
                List<SwitchyardDispatchEntity> extras = lockDue(em, sharing, now, limit - 1).stream()
                        .filter(row -> row.getSourceCluster() == source && epoch.equals(row.getEpoch()))
                        .toList();
                Map<String, Set<String>> extraOwners = ownersOf(em, extras.stream().map(SwitchyardDispatchEntity::getGroupId).toList());
                Set<String> claimedIds = new TreeSet<>(extraOwners.keySet());
                claimedIds.add(candidate);
                Set<String> extraBlocked = blockedOwners(em, source, epoch, union(extraOwners.values()), claimedIds, now);
                for (SwitchyardDispatchEntity extra : extras) {
                    Set<String> touched = extraOwners.getOrDefault(extra.getGroupId(), Set.of());
                    if (touched.stream().noneMatch(extraBlocked::contains)) {
                        claimed.add(extra);
                        owners.put(extra.getGroupId(), touched);
                    }
                }
            }
        }
        String attemptId = UUID.randomUUID().toString();
        claimed.sort(Comparator.comparing(SwitchyardDispatchEntity::getGroupId));
        for (SwitchyardDispatchEntity row : claimed) {
            row.setState(DispatchState.RESERVED);
            row.setAttemptId(attemptId);
            row.setRoute(route);
            row.setIncarnation(incarnation);
            row.setRetryFence(fence);
            row.setDueAt(fence);
        }
        em.flush();
        return new ClaimResult(new Claim(attemptId, claimed.stream().map(SwitchyardDispatchEntity::getGroupId).toList(), union(owners.values()),
                fence), null);
    }

    /** Marks a committed reservation in flight before its I/O, only if every one of its groups still holds it. */
    public static boolean markInFlight(EntityManager em, Claim claim) {
        int updated = em.createQuery("UPDATE SwitchyardDispatchEntity d SET d.state = :inFlight, d.version = d.version + 1"
                + " WHERE d.attemptId = :attempt AND d.state = :reserved AND d.groupId IN :groups")
                .setParameter("inFlight", DispatchState.IN_FLIGHT)
                .setParameter("attempt", claim.attemptId())
                .setParameter("reserved", DispatchState.RESERVED)
                .setParameter("groups", claim.groupIds())
                .executeUpdate();
        return updated == claim.groupIds().size();
    }

    /** Returns an unsent reservation to pending, due at {@code dueAt}, without a fence; groups that have moved on are left alone. */
    public static int cancel(EntityManager em, String attemptId, long dueAt) {
        return em.createQuery("UPDATE SwitchyardDispatchEntity d SET d.state = :pending, d.attemptId = NULL, d.retryFence = NULL, d.dueAt = :due,"
                + " d.version = d.version + 1 WHERE d.attemptId = :attempt AND d.state = :reserved")
                .setParameter("pending", DispatchState.PENDING)
                .setParameter("due", dueAt)
                .setParameter("attempt", attemptId)
                .setParameter("reserved", DispatchState.RESERVED)
                .executeUpdate();
    }

    /**
     * Records a failed attempt of a group read at {@code expectedVersion}: pending again, retried at {@code retryAt}, failing since its first
     * failure. A row that another transaction changed since, or that a later attempt holds, is left alone; a concurrent change after the read
     * fails the flush with an optimistic lock exception.
     */
    public static boolean fail(EntityManager em, String groupId, String attemptId, long expectedVersion, long retryAt, String reason, long now) {
        SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, groupId);
        if (row == null || row.getVersion() != expectedVersion || !attemptId.equals(row.getAttemptId())) {
            return false;
        }
        row.setState(DispatchState.PENDING);
        row.setDueAt(retryAt);
        row.setReason(reason);
        if (row.getFailedSince() == null) {
            row.setFailedSince(now);
        }
        em.flush();
        return true;
    }

    /** Retires a group confirmed for {@code attemptId}: its obligations, owner relations and dispatch row, all in the caller's transaction. */
    public static boolean retire(EntityManager em, String groupId, String attemptId) {
        SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, groupId, LockModeType.PESSIMISTIC_WRITE);
        if (row == null || !attemptId.equals(row.getAttemptId())) {
            return false;
        }
        delete(em, row);
        return true;
    }

    /**
     * Settles the groups of {@code attemptId} that the dispositions name, each as a whole by its worst disposition: a dead letter if any
     * obligation failed permanently, else pending again at the latest retry time if any failed for now, else retired once every obligation is
     * resolved. A group that a newer attempt or a requeue holds is left alone. Returns the number of groups changed.
     */
    public static int settle(EntityManager em, String attemptId, Map<String, Disposition> dispositions, long now) {
        int settled = 0;
        for (Map.Entry<String, List<String>> group : groupsOf(em, dispositions.keySet()).entrySet()) {
            SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, group.getKey(), LockModeType.PESSIMISTIC_WRITE);
            if (row == null || !attemptId.equals(row.getAttemptId())) {
                continue;
            }
            List<Disposition> reported = group.getValue().stream().map(dispositions::get).toList();
            Disposition dead = reported.stream().filter(d -> d.kind() == Disposition.Kind.DEAD_LETTER).findFirst().orElse(null);
            List<Disposition> retries = reported.stream().filter(d -> d.kind() == Disposition.Kind.RETRY).toList();
            if (dead != null) {
                row.setState(DispatchState.DEAD_LETTER);
                row.setDueAt(null);
                row.setReason(dead.reason());
                failing(row, now);
            } else if (!retries.isEmpty()) {
                row.setState(DispatchState.PENDING);
                row.setDueAt(retries.stream().mapToLong(Disposition::dueAt).max().orElseThrow());
                row.setReason(retries.get(0).reason());
                failing(row, now);
            } else if (group.getValue().size() == size(em, row.getGroupId())) {
                delete(em, row);
            } else {
                continue;
            }
            settled++;
        }
        em.flush();
        return settled;
    }

    /**
     * Makes the pending or dead-lettered groups of the named obligations, or all dead letters if {@code obligationIds} is null, pending again
     * with the time restarted, never before the fence of their last attempt; dropping the attempt makes its late outcomes stale. Returns the
     * number of obligations requeued.
     */
    public static int requeue(EntityManager em, ClusterName source, String epoch, String realmId, Collection<String> obligationIds, long now) {
        int count = 0;
        for (String groupId : selected(em, source, epoch, realmId, obligationIds)) {
            SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, groupId, LockModeType.PESSIMISTIC_WRITE);
            if (row == null || row.getState() != DispatchState.DEAD_LETTER && (obligationIds == null || row.getState() != DispatchState.PENDING)) {
                continue;
            }
            row.setState(DispatchState.PENDING);
            row.setDueAt(row.getRetryFence() == null ? now : Math.max(now, row.getRetryFence()));
            row.setAttemptId(null);
            row.setFailedSince(null);
            row.setReason(null);
            count += (int) size(em, groupId);
        }
        em.flush();
        return count;
    }

    /**
     * Removes the groups of the named obligations, or all dead letters if {@code obligationIds} is null, without a receipt: removal is not
     * confirmation. Returns the number of obligations removed.
     */
    public static int remove(EntityManager em, ClusterName source, String epoch, String realmId, Collection<String> obligationIds) {
        int count = 0;
        for (String groupId : selected(em, source, epoch, realmId, obligationIds)) {
            SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, groupId, LockModeType.PESSIMISTIC_WRITE);
            if (row == null || obligationIds == null && row.getState() != DispatchState.DEAD_LETTER) {
                continue;
            }
            count += (int) size(em, groupId);
            delete(em, row);
        }
        return count;
    }

    /** The realm's obligations of {@code source} and {@code epoch}, oldest first, at most {@code max}. */
    public static List<Entry> list(EntityManager em, ClusterName source, String epoch, String realmId, int max) {
        return em.createQuery("SELECT b.obligationId, b.groupId, b.realmId, b.ownerKey, b.kind, d.state, d.reason, b.createdAt, d.dueAt"
                + " FROM SwitchyardObligationEntity b, SwitchyardDispatchEntity d WHERE d.groupId = b.groupId AND b.sourceCluster = :source"
                + " AND b.epoch = :epoch AND b.realmId = :realm ORDER BY b.createdAt, b.groupId, b.groupPosition", Object[].class)
                .setParameter("source", source)
                .setParameter("epoch", epoch)
                .setParameter("realm", realmId)
                .setMaxResults(max)
                .getResultList().stream()
                .map(r -> new Entry((String) r[0], (String) r[1], (String) r[2], (String) r[3], (String) r[4], (DispatchState) r[5], (String) r[6],
                        (Long) r[7], (Long) r[8]))
                .toList();
    }

    private static void failing(SwitchyardDispatchEntity row, long now) {
        if (row.getFailedSince() == null) {
            row.setFailedSince(now);
        }
    }

    private static long size(EntityManager em, String groupId) {
        return em.createQuery("SELECT COUNT(b) FROM SwitchyardObligationEntity b WHERE b.groupId = :group", Long.class)
                .setParameter("group", groupId)
                .getSingleResult();
    }

    /** The groups of the obligations, in stable ID order so concurrent settlements lock them in the same order. */
    private static Map<String, List<String>> groupsOf(EntityManager em, Collection<String> obligationIds) {
        Map<String, List<String>> groups = new TreeMap<>();
        if (obligationIds.isEmpty()) {
            return groups;
        }
        for (Object[] row : em.createQuery("SELECT b.groupId, b.obligationId FROM SwitchyardObligationEntity b WHERE b.obligationId IN :ids",
                Object[].class).setParameter("ids", obligationIds).getResultList()) {
            groups.computeIfAbsent((String) row[0], g -> new ArrayList<>()).add((String) row[1]);
        }
        return groups;
    }

    private static List<String> selected(EntityManager em, ClusterName source, String epoch, String realmId, Collection<String> obligationIds) {
        if (obligationIds != null && obligationIds.isEmpty()) {
            return List.of();
        }
        String query = "SELECT DISTINCT b.groupId FROM SwitchyardObligationEntity b, SwitchyardDispatchEntity d WHERE d.groupId = b.groupId"
                + " AND b.sourceCluster = :source AND b.epoch = :epoch AND b.realmId = :realm"
                + (obligationIds == null ? " AND d.state = :dead" : " AND b.obligationId IN :ids") + " ORDER BY b.groupId";
        var select = em.createQuery(query, String.class).setParameter("source", source).setParameter("epoch", epoch).setParameter("realm", realmId);
        return (obligationIds == null ? select.setParameter("dead", DispatchState.DEAD_LETTER) : select.setParameter("ids", obligationIds))
                .getResultList();
    }

    private static void delete(EntityManager em, SwitchyardDispatchEntity row) {
        List<Object[]> members = em.createQuery("SELECT b.obligationId, b.ownerKey, b.containerKey FROM SwitchyardObligationEntity b"
                + " WHERE b.groupId = :group", Object[].class)
                .setParameter("group", row.getGroupId())
                .getResultList();
        Set<String> obligations = new TreeSet<>();
        Set<String> owners = new TreeSet<>();
        for (Object[] member : members) {
            obligations.add((String) member[0]);
            owners.addAll(owners((String) member[1], (String) member[2]));
        }
        if (!owners.isEmpty()) {
            em.createQuery("DELETE FROM SwitchyardOwnerEntity o WHERE o.ownerKey IN :owners AND o.obligationId IN :obligations")
                    .setParameter("owners", owners)
                    .setParameter("obligations", obligations)
                    .executeUpdate();
        }
        em.createQuery("DELETE FROM SwitchyardObligationEntity b WHERE b.groupId = :group").setParameter("group", row.getGroupId()).executeUpdate();
        em.remove(row);
        em.flush();
    }

    private static boolean isDue(SwitchyardDispatchEntity row, long now) {
        return row.getState() == DispatchState.PENDING && row.getDueAt() != null && row.getDueAt() <= now
                || RECLAIMABLE.contains(row.getState()) && row.getRetryFence() != null && row.getRetryFence() < now;
    }

    private static List<SwitchyardDispatchEntity> lockDue(EntityManager em, Collection<String> groupIds, long now, int limit) {
        return em.createQuery("SELECT d FROM SwitchyardDispatchEntity d WHERE d.groupId IN :groups AND ((d.state = :pending AND d.dueAt <= :now)"
                + " OR (d.state IN :reclaimable AND d.retryFence < :now)) ORDER BY d.groupId", SwitchyardDispatchEntity.class)
                .setParameter("groups", groupIds)
                .setParameter("pending", DispatchState.PENDING)
                .setParameter("reclaimable", RECLAIMABLE)
                .setParameter("now", now)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                .setHint(LOCK_TIMEOUT, SKIP_LOCKED)
                .setMaxResults(limit)
                .getResultList();
    }

    private static Map<String, Set<String>> ownersOf(EntityManager em, List<String> groupIds) {
        Map<String, Set<String>> owners = new TreeMap<>();
        if (groupIds.isEmpty()) {
            return owners;
        }
        for (Object[] row : em.createQuery("SELECT b.groupId, b.ownerKey, b.containerKey FROM SwitchyardObligationEntity b WHERE b.groupId IN :groups",
                Object[].class).setParameter("groups", groupIds).getResultList()) {
            owners.computeIfAbsent((String) row[0], g -> new TreeSet<>()).addAll(owners((String) row[1], (String) row[2]));
        }
        return owners;
    }

    private static List<String> sharingGroups(EntityManager em, ClusterName source, String epoch, Set<String> owners, String except) {
        if (owners.isEmpty()) {
            return List.of();
        }
        return em.createQuery("SELECT DISTINCT b.groupId FROM SwitchyardOwnerEntity o, SwitchyardObligationEntity b WHERE o.ownerKey IN :owners"
                + " AND b.obligationId = o.obligationId AND b.sourceCluster = :source AND b.epoch = :epoch AND b.groupId <> :except", String.class)
                .setParameter("owners", owners)
                .setParameter("source", source)
                .setParameter("epoch", epoch)
                .setParameter("except", except)
                .getResultList();
    }

    /** The owners among {@code owners} with an attempt in flight before its fence, or accepted into a queue, outside {@code claimed}. */
    private static Set<String> blockedOwners(EntityManager em, ClusterName source, String epoch, Set<String> owners, Set<String> claimed, long now) {
        if (owners.isEmpty()) {
            return Set.of();
        }
        return new TreeSet<>(em.createQuery("SELECT DISTINCT o.ownerKey FROM SwitchyardOwnerEntity o, SwitchyardObligationEntity b,"
                + " SwitchyardDispatchEntity d WHERE o.ownerKey IN :owners AND b.obligationId = o.obligationId AND b.sourceCluster = :source"
                + " AND b.epoch = :epoch AND d.groupId = b.groupId AND d.groupId NOT IN :claimed"
                + " AND ((d.state = :inFlight AND d.retryFence >= :now) OR d.state = :queued)", String.class)
                .setParameter("owners", owners)
                .setParameter("source", source)
                .setParameter("epoch", epoch)
                .setParameter("claimed", claimed)
                .setParameter("inFlight", DispatchState.IN_FLIGHT)
                .setParameter("queued", DispatchState.QUEUED)
                .setParameter("now", now)
                .getResultList());
    }

    private static Set<String> owners(String ownerKey, String containerKey) {
        Set<String> owners = new TreeSet<>();
        if (ownerKey != null) {
            owners.add(ownerKey);
        }
        if (containerKey != null) {
            owners.add(containerKey);
        }
        return owners;
    }

    private static Set<String> union(Collection<Set<String>> sets) {
        Set<String> all = new TreeSet<>();
        sets.forEach(all::addAll);
        return all;
    }
}
