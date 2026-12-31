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
import java.util.function.LongUnaryOperator;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.keycloak.switchyard.common.ApplyAnswer;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CrossingChange;
import org.keycloak.switchyard.common.FederatedUserUpsert;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.common.SingleUseRemove;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserUpsert;
import org.keycloak.switchyard.spi.outbox.OutboxEntries;
import org.keycloak.switchyard.spi.outbox.OwnerKeys;
import org.switchyardforkeycloak.spi.store.Buckets;
import org.switchyardforkeycloak.spi.store.DispatchState;
import org.switchyardforkeycloak.spi.store.SwitchyardDispatchEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardListedAttemptEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardObligationEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardOwnerEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardReleaseEntity;

/**
 * Records immutable obligations with one dispatch row per scheduling group, and claims due groups for one attempt (D-364, D-365, D-366).
 * Every method runs in the caller's transaction; a claim commits its reservation before any network I/O, and never waits for a locked row.
 * A group is all or nothing: it is confirmed, retried, dead-lettered, requeued and removed as a whole, as the target applies it in one
 * transaction and its receipts make a repeated send of already applied items harmless (R-APL-38).
 */
public final class DispatchStore {

    private static final Set<String> UPDATE_KINDS = Set.of(UserUpsert.TYPE, FederatedUserUpsert.TYPE, SessionSync.TYPE, SingleUsePut.TYPE);
    private static final Set<String> END_KINDS = Set.of(SessionLogout.TYPE, UserDelete.TYPE, SingleUseRemove.TYPE);

    private static final String LOCK_TIMEOUT = "jakarta.persistence.lock.timeout";

    /** The lock timeout that makes Hibernate skip locked rows instead of waiting, {@code FOR NO KEY UPDATE SKIP LOCKED} on PostgreSQL. */
    private static final int SKIP_LOCKED = -2;

    private static final int REASON_LENGTH = 64;
    private static final List<DispatchState> RECLAIMABLE = List.of(DispatchState.RESERVED, DispatchState.IN_FLIGHT);
    private static final List<DispatchState> WAITING = List.of(DispatchState.PENDING, DispatchState.PARKED);

    /** The reason of a group that the other cluster returned (R-SPI-122). */
    public static final String CROSSING_CHANGE = "CROSSING_CHANGE";

    private DispatchStore() {
    }

    /** One obligation of a new group; the owner key is its entity and the container key the user of a session, both optional. */
    public record NewObligation(String obligationId, String realmId, String kind, String ownerKey, String containerKey, String sealedItem,
            String sealedHeader) {
    }

    /**
     * A reserved attempt: its groups in stable ID order, the owners they touch, the absolute fence before which nobody reclaims them, and what
     * each group held before, which a cancellation restores.
     */
    public record Claim(String attemptId, List<String> groupIds, Set<String> owners, long fence, Map<String, Prior> priors) {
    }

    /** A group's attempt, due time and fence before a claim reserved it. */
    public record Prior(String attemptId, Long dueAt, Long fence) {
    }

    /** One obligation of a claimed group, in recording order within its group. */
    public record Member(String obligationId, String groupId, int position, String realmId, String kind, String ownerKey, String containerKey,
            String sealedItem, String sealedHeader, long createdAt) {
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

    /** How a failed group of a delivered batch settles, as the controller reports it. */
    public record Disposition(Kind kind, long dueAt, String reason) {

        public enum Kind {
            /** Failed for now: the group is pending again at {@code dueAt}. */
            RETRY,
            /**
             * Refused as the other cluster lacks an object it names: pending again after the backoff of the time it has been failing, and a dead
             * letter once its ready time runs out (R-SPI-127, R-SPI-81).
             */
            LIMITED,
            /** Failed permanently: the group is kept for the administrator with the reason (R-SPI-113). */
            DEAD_LETTER
        }

        public static Disposition retry(long dueAt, String reason) {
            return new Disposition(Kind.RETRY, dueAt, reason);
        }

        public static Disposition limited(String reason) {
            return new Disposition(Kind.LIMITED, 0, reason);
        }

        public static Disposition deadLetter(String reason) {
            return new Disposition(Kind.DEAD_LETTER, 0, reason);
        }
    }

    /**
     * The ready time of a limited retry (R-SPI-81): since when the route's destination has been ready, the time after which the group becomes a
     * dead letter, and the delay before a further send, from how long the group has been failing.
     */
    public record RetryLimit(long readySince, long maxRetryMillis, LongUnaryOperator backoff) {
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
        return dueRows(em, source, epoch, startBucket, now, limit).stream().map(row -> (String) row[0]).toList();
    }

    /** A due group with its bucket and the owners its obligations touch, for a scheduler that keeps work on one owner off parallel workers. */
    public record Candidate(String groupId, short bucket, Set<String> owners) {
    }

    /** As {@link #due}, with each candidate's bucket and owners. */
    public static List<Candidate> candidates(EntityManager em, ClusterName source, String epoch, int startBucket, long now, int limit) {
        List<Object[]> rows = dueRows(em, source, epoch, startBucket, now, limit);
        Map<String, Set<String>> owners = ownersOf(em, rows.stream().map(row -> (String) row[0]).toList());
        return rows.stream().map(row -> new Candidate((String) row[0], (Short) row[1], owners.getOrDefault((String) row[0], Set.of()))).toList();
    }

    private static List<Object[]> dueRows(EntityManager em, ClusterName source, String epoch, int startBucket, long now, int limit) {
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < Buckets.COUNT && rows.size() < limit; i++) {
            short bucket = (short) Math.floorMod(startBucket + i, Buckets.COUNT);
            rows.addAll(em.createQuery("SELECT d.groupId, d.bucket FROM SwitchyardDispatchEntity d WHERE d.sourceCluster = :source"
                    + " AND d.epoch = :epoch AND d.bucket = :bucket AND d.dueAt <= :now ORDER BY d.dueAt, d.groupId", Object[].class)
                    .setParameter("source", source)
                    .setParameter("epoch", epoch)
                    .setParameter("bucket", bucket)
                    .setParameter("now", now)
                    .setMaxResults(limit - rows.size())
                    .getResultList());
        }
        return rows;
    }

    /**
     * Claims the candidate with every other due group that shares an owner with it, up to {@code limit} groups, and reserves them for a fresh
     * attempt until {@code fence}. Locked rows are skipped, never waited for; a busy, undue or blocked candidate leaves the whole claim, and an
     * optional group that would block it stays behind. The caller commits the reservation before sending.
     */
    public static ClaimResult claim(EntityManager em, String candidate, ClusterName source, String epoch, long now, long fence, CaptureRoute route,
            String incarnation, int limit) {
        return claim(em, candidate, source, epoch, now, fence, route, incarnation, limit, false);
    }

    /**
     * Claims as {@link #claim(EntityManager, String, ClusterName, String, long, long, CaptureRoute, String, int)} does; with {@code live}, the
     * candidate is also eligible before it is due if no attempt has started it, as the live dispatch after its commit is its first attempt
     * (R-SPI-102). A queued group on a shared owner does not block a send through the same queue {@code incarnation} on the proxy route.
     */
    public static ClaimResult claim(EntityManager em, String candidate, ClusterName source, String epoch, long now, long fence, CaptureRoute route,
            String incarnation, int limit, boolean live) {
        List<SwitchyardDispatchEntity> locked = live ? lockFresh(em, candidate, now) : lockDue(em, List.of(candidate), now, 1);
        if (locked.isEmpty()) {
            SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, candidate);
            return ClaimResult.refused(row == null || isDue(row, now) ? Refusal.BUSY : Refusal.NOT_DUE);
        }
        SwitchyardDispatchEntity first = locked.get(0);
        if (first.getSourceCluster() != source || !epoch.equals(first.getEpoch())) {
            return ClaimResult.refused(Refusal.NOT_DUE);
        }
        // R-SPI-123: a due group's earlier send has no open outcome left, so what it marked is settled instead of sent again
        if (!settleMarked(em, first, now)) {
            return ClaimResult.refused(Refusal.BUSY);
        }
        Map<String, Set<String>> owners = new TreeMap<>(ownersOf(em, List.of(candidate)));
        Set<String> blocked = blockedOwners(em, source, epoch, union(owners.values()), Set.of(candidate), now, route, incarnation);
        if (!blocked.isEmpty() || !earlierSingleUse(em, source, epoch, candidate, union(owners.values())).isEmpty()
                || !heldByEnds(em, source, epoch, List.of(candidate)).isEmpty()) {
            return ClaimResult.refused(Refusal.BLOCKED);
        }
        List<SwitchyardDispatchEntity> claimed = new ArrayList<>(locked);
        if (limit > 1) {
            List<String> sharing = sharingGroups(em, source, epoch, union(owners.values()), candidate);
            if (!sharing.isEmpty()) {
                List<SwitchyardDispatchEntity> extras = lockDue(em, sharing, now, limit - 1).stream()
                        .filter(row -> row.getSourceCluster() == source && epoch.equals(row.getEpoch()))
                        .filter(row -> settleMarked(em, row, now))
                        .toList();
                Map<String, Set<String>> extraOwners = ownersOf(em, extras.stream().map(SwitchyardDispatchEntity::getGroupId).toList());
                Set<String> claimedIds = new TreeSet<>(extraOwners.keySet());
                claimedIds.add(candidate);
                Set<String> extraBlocked = blockedOwners(em, source, epoch, union(extraOwners.values()), claimedIds, now, route, incarnation);
                Set<String> held = heldByEnds(em, source, epoch, extraOwners.keySet());
                for (SwitchyardDispatchEntity extra : extras) {
                    Set<String> touched = extraOwners.getOrDefault(extra.getGroupId(), Set.of());
                    // R-SPI-121: a claim orders its groups by ID, so a single-use key's group goes in a claim of its own
                    if (!held.contains(extra.getGroupId())
                            && touched.stream().noneMatch(owner -> extraBlocked.contains(owner) || OwnerKeys.isSingleUse(owner))) {
                        claimed.add(extra);
                        owners.put(extra.getGroupId(), touched);
                    }
                }
            }
        }
        String attemptId = UUID.randomUUID().toString();
        claimed.sort(Comparator.comparing(SwitchyardDispatchEntity::getGroupId));
        Map<String, Prior> priors = new TreeMap<>();
        for (SwitchyardDispatchEntity row : claimed) {
            priors.put(row.getGroupId(), new Prior(row.getAttemptId(), row.getDueAt(), row.getRetryFence()));
            row.setState(DispatchState.RESERVED);
            row.setAttemptId(attemptId);
            row.setRoute(route);
            row.setIncarnation(incarnation);
            row.setRetryFence(fence);
            row.setDueAt(fence);
        }
        em.flush();
        return new ClaimResult(new Claim(attemptId, claimed.stream().map(SwitchyardDispatchEntity::getGroupId).toList(), union(owners.values()),
                fence, priors), null);
    }

    /**
     * The owners among {@code owners} that own an obligation of a group outside {@code claimed} that is not retired yet, sent or not: a send
     * that depends on such an owner carries its current state, as that group may not have reached the destination (T-408). A parked group does
     * not count, as the other cluster refuses what it would carry (R-SPI-74, R-SPI-122).
     */
    public static Set<String> outstanding(EntityManager em, ClusterName source, String epoch, Set<String> owners, Collection<String> claimed) {
        if (owners.isEmpty()) {
            return Set.of();
        }
        return new TreeSet<>(em.createQuery("SELECT DISTINCT b.ownerKey FROM SwitchyardObligationEntity b, SwitchyardDispatchEntity d"
                + " WHERE b.ownerKey IN :owners AND b.sourceCluster = :source AND b.epoch = :epoch AND d.groupId = b.groupId"
                + " AND d.groupId NOT IN :claimed AND d.state <> :parked", String.class)
                .setParameter("owners", owners)
                .setParameter("source", source)
                .setParameter("epoch", epoch)
                .setParameter("claimed", claimed)
                .setParameter("parked", DispatchState.PARKED)
                .getResultList());
    }

    /**
     * Rechecks a committed reservation under the guard before its I/O: {@link Refusal#BUSY} if a group no longer holds it, {@link Refusal#BLOCKED}
     * if an attempt in flight or a queue acceptance on a shared owner now precedes it (R-SPI-76), else {@code null}.
     */
    public static Refusal recheck(EntityManager em, Claim claim, ClusterName source, String epoch, CaptureRoute route, String incarnation, long now) {
        long held = em.createQuery("SELECT COUNT(d) FROM SwitchyardDispatchEntity d WHERE d.attemptId = :attempt AND d.state = :reserved"
                + " AND d.groupId IN :groups", Long.class)
                .setParameter("attempt", claim.attemptId())
                .setParameter("reserved", DispatchState.RESERVED)
                .setParameter("groups", claim.groupIds())
                .getSingleResult();
        if (held != claim.groupIds().size()) {
            return Refusal.BUSY;
        }
        Set<String> blocked = blockedOwners(em, source, epoch, claim.owners(), new TreeSet<>(claim.groupIds()), now, route, incarnation);
        return blocked.isEmpty() ? null : Refusal.BLOCKED;
    }

    /** The obligations of the groups, by group and recording position. */
    public static List<Member> members(EntityManager em, Collection<String> groupIds) {
        if (groupIds.isEmpty()) {
            return List.of();
        }
        return em.createQuery("SELECT b FROM SwitchyardObligationEntity b WHERE b.groupId IN :groups ORDER BY b.groupId, b.groupPosition",
                SwitchyardObligationEntity.class)
                .setParameter("groups", groupIds)
                .getResultList().stream()
                .map(b -> new Member(b.getObligationId(), b.getGroupId(), b.getGroupPosition(), b.getRealmId(), b.getKind(), b.getOwnerKey(),
                        b.getContainerKey(), b.getSealedItem(), b.getSealedHeader(), b.getCreatedAt()))
                .toList();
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

    /**
     * Marks a committed reservation in flight before its I/O, only if every one of its groups still holds it, with the attempt's actual fence,
     * which is also when it is due again without an outcome (R-SPI-90).
     */
    public static boolean markInFlight(EntityManager em, Claim claim, long fence) {
        int updated = em.createQuery("UPDATE SwitchyardDispatchEntity d SET d.state = :inFlight, d.retryFence = :fence, d.dueAt = :fence,"
                + " d.version = d.version + 1 WHERE d.attemptId = :attempt AND d.state = :reserved AND d.groupId IN :groups")
                .setParameter("inFlight", DispatchState.IN_FLIGHT)
                .setParameter("fence", fence)
                .setParameter("attempt", claim.attemptId())
                .setParameter("reserved", DispatchState.RESERVED)
                .setParameter("groups", claim.groupIds())
                .executeUpdate();
        return updated == claim.groupIds().size();
    }

    /**
     * Returns an unsent reservation to what its groups held before, due no earlier than {@code dueAt}, without a fence of its own: a prior fence
     * and a later prior due time stay (R-SPI-90). Groups that have moved on are left alone.
     */
    public static int cancel(EntityManager em, Claim claim, long dueAt) {
        int cancelled = 0;
        for (String groupId : claim.groupIds()) {
            Prior prior = claim.priors().getOrDefault(groupId, new Prior(null, null, null));
            long due = Math.max(dueAt, Math.max(prior.dueAt() == null ? dueAt : prior.dueAt(), prior.fence() == null ? dueAt : prior.fence()));
            cancelled += em.createQuery("UPDATE SwitchyardDispatchEntity d SET d.state = :pending, d.attemptId = :prior, d.retryFence = :fence,"
                    + " d.dueAt = :due, d.version = d.version + 1 WHERE d.groupId = :group AND d.attemptId = :attempt AND d.state = :reserved")
                    .setParameter("pending", DispatchState.PENDING)
                    .setParameter("prior", prior.attemptId())
                    .setParameter("fence", prior.fence())
                    .setParameter("due", due)
                    .setParameter("group", groupId)
                    .setParameter("attempt", claim.attemptId())
                    .setParameter("reserved", DispatchState.RESERVED)
                    .executeUpdate();
        }
        return cancelled;
    }

    /**
     * Records that the controller accepted the attempt into queue {@code incarnation}: no longer due, and no longer failing, until its outcome
     * (R-SPI-109). Only groups that the attempt still holds in flight change.
     */
    public static int queued(EntityManager em, String attemptId, Collection<String> groupIds, String incarnation) {
        return em.createQuery("UPDATE SwitchyardDispatchEntity d SET d.state = :queued, d.incarnation = :incarnation, d.dueAt = NULL,"
                + " d.failedSince = NULL, d.reason = NULL, d.version = d.version + 1 WHERE d.attemptId = :attempt AND d.state = :inFlight"
                + " AND d.groupId IN :groups")
                .setParameter("queued", DispatchState.QUEUED)
                .setParameter("incarnation", incarnation)
                .setParameter("attempt", attemptId)
                .setParameter("inFlight", DispatchState.IN_FLIGHT)
                .setParameter("groups", groupIds)
                .executeUpdate();
    }

    /** A group accepted into a queue, at the version it was read, for a later reschedule only if nothing changed it since (R-SPI-107, R-SPI-117). */
    public record Queued(String groupId, long version) {
    }

    /**
     * The next page after {@code after}, in the order of the primary key, of the groups accepted into a queue other than {@code current}, for the
     * sweep that follows a replaced queue (R-SPI-107). It filters by source, epoch and state, without an index on the incarnation.
     */
    public static List<Queued> obsoleteQueued(EntityManager em, ClusterName source, String epoch, String current, String after, int limit) {
        return queuedPage(em, source, epoch, "(d.incarnation IS NULL OR d.incarnation <> :incarnation)", current, after, limit);
    }

    /** As {@link #obsoleteQueued}, the groups accepted into queue {@code incarnation}, for a retry once that queue is idle (R-SPI-117). */
    public static List<Queued> queuedIn(EntityManager em, ClusterName source, String epoch, String incarnation, String after, int limit) {
        return queuedPage(em, source, epoch, "d.incarnation = :incarnation", incarnation, after, limit);
    }

    private static List<Queued> queuedPage(EntityManager em, ClusterName source, String epoch, String incarnationClause, String incarnation,
            String after, int limit) {
        return em.createQuery("SELECT d.groupId, d.version FROM SwitchyardDispatchEntity d WHERE d.sourceCluster = :source AND d.epoch = :epoch"
                + " AND d.state = :queued AND " + incarnationClause + " AND d.groupId > :after ORDER BY d.groupId", Object[].class)
                .setParameter("source", source)
                .setParameter("epoch", epoch)
                .setParameter("queued", DispatchState.QUEUED)
                .setParameter("incarnation", incarnation)
                .setParameter("after", after == null ? "" : after)
                .setMaxResults(limit)
                .getResultStream()
                .map(row -> new Queued((String) row[0], (Long) row[1]))
                .toList();
    }

    /**
     * Makes the groups due at {@code now} for an ordered redelivery, each only if it is still queued at the version it was read: a group that an
     * outcome settled, another node rescheduled or a new attempt holds is left alone. The groups keep their attempt, so its late outcome still
     * settles them until another attempt claims them, and their obligation IDs, so the target recognises what it applied. Returns the number
     * rescheduled.
     */
    public static int reschedule(EntityManager em, Collection<Queued> groups, long now) {
        return reschedule(em, groups, now, false);
    }

    /**
     * Makes the groups that the controller accepted into a queue that it has since replaced due at {@code fence}, each only if it is still
     * queued at the version it was read, as {@link #reschedule(EntityManager, Collection, long)}: the old queue may still deliver them until
     * its request timed out, so the fence also holds back the later groups of their owners and their obligations are never released if they
     * are all single-use (D-387). Returns the number rescheduled.
     */
    public static int rescheduleLost(EntityManager em, Collection<Queued> groups, long fence) {
        return reschedule(em, groups, fence, true);
    }

    private static int reschedule(EntityManager em, Collection<Queued> groups, long dueAt, boolean fenced) {
        int changed = 0;
        List<String> rescheduled = new ArrayList<>();
        for (Queued group : groups) {
            int one = em.createQuery("UPDATE SwitchyardDispatchEntity d SET d.state = :pending, d.dueAt = :due,"
                    + (fenced ? " d.retryFence = :due," : "") + " d.version = d.version + 1"
                    + " WHERE d.groupId = :group AND d.version = :version AND d.state = :queued")
                    .setParameter("pending", DispatchState.PENDING)
                    .setParameter("due", dueAt)
                    .setParameter("group", group.groupId())
                    .setParameter("version", group.version())
                    .setParameter("queued", DispatchState.QUEUED)
                    .executeUpdate();
            changed += one;
            if (one > 0) {
                rescheduled.add(group.groupId());
            }
        }
        if (fenced) {
            noRelease(em, rescheduled);
        }
        return changed;
    }

    /**
     * Makes the groups due at {@code fence} that an attempt recorded as accepted into a queue other than {@code current}: an acceptance that
     * committed while the queue was replaced, behind the sweep's position (R-SPI-107). As {@link #rescheduleLost}, the fence holds back their
     * owners and single-use-only groups are never released (D-387). Returns the number rescheduled.
     */
    public static int rescheduleObsolete(EntityManager em, Collection<String> groupIds, String current, long fence) {
        List<String> obsolete = em.createQuery("SELECT d.groupId FROM SwitchyardDispatchEntity d WHERE d.groupId IN :groups AND d.state = :queued"
                + " AND (d.incarnation IS NULL OR d.incarnation <> :current)", String.class)
                .setParameter("groups", groupIds)
                .setParameter("queued", DispatchState.QUEUED)
                .setParameter("current", current)
                .getResultList();
        if (obsolete.isEmpty()) {
            return 0;
        }
        int changed = em.createQuery("UPDATE SwitchyardDispatchEntity d SET d.state = :pending, d.dueAt = :fence, d.retryFence = :fence,"
                + " d.version = d.version + 1 WHERE d.groupId IN :groups AND d.state = :queued AND (d.incarnation IS NULL OR d.incarnation <> :current)")
                .setParameter("pending", DispatchState.PENDING)
                .setParameter("fence", fence)
                .setParameter("groups", obsolete)
                .setParameter("queued", DispatchState.QUEUED)
                .setParameter("current", current)
                .executeUpdate();
        noRelease(em, obsolete);
        return changed;
    }

    /**
     * Records a failed attempt: pending again at {@code retryAt}, failing since its first failure, which a retry does not clear (R-SPI-109).
     * The groups keep the attempt, so its late confirmation still settles them until another attempt claims them. An uncertain attempt keeps
     * its fence, which holds back other attempts on its owners, as the destination may still apply it; a certain failure drops the fence. Only
     * groups that the attempt still holds in flight change. A certain failure settles the obligations marked to settle on the outcome (R-SPI-123).
     */
    public static int failed(EntityManager em, String attemptId, Collection<String> groupIds, long retryAt, String reason, long now,
            boolean uncertain) {
        if (groupIds.isEmpty()) {
            return 0;
        }
        if (!uncertain) {
            // R-SPI-123: nothing of a certain failure applies, so what the group marked is settled instead of sent again
            for (SwitchyardDispatchEntity row : held(em, attemptId, groupIds, List.of(DispatchState.IN_FLIGHT))) {
                settleMarked(em, row, now);
            }
        }
        return em.createQuery("UPDATE SwitchyardDispatchEntity d SET d.state = :pending, d.dueAt = :retry, d.reason = :reason,"
                + (uncertain ? "" : " d.retryFence = NULL,")
                + " d.failedSince = COALESCE(d.failedSince, :now), d.version = d.version + 1 WHERE d.attemptId = :attempt AND d.state = :inFlight"
                + " AND d.groupId IN :groups")
                .setParameter("pending", DispatchState.PENDING)
                .setParameter("retry", retryAt)
                .setParameter("reason", code(reason))
                .setParameter("now", now)
                .setParameter("attempt", attemptId)
                .setParameter("inFlight", DispatchState.IN_FLIGHT)
                .setParameter("groups", groupIds)
                .executeUpdate();
    }

    /**
     * Marks the groups whose obligations all have single-use keys so that their obligations are never released: an attempt of theirs with an
     * unknown outcome can still apply after its fence, as no lock of {@code Guard} holds it back (D-387, L-43). Returns the number marked.
     */
    public static int noRelease(EntityManager em, Collection<String> groupIds) {
        if (groupIds.isEmpty()) {
            return 0;
        }
        return em.createQuery("UPDATE SwitchyardDispatchEntity d SET d.noRelease = true WHERE d.groupId IN :groups AND NOT EXISTS"
                + " (SELECT b.obligationId FROM SwitchyardObligationEntity b WHERE b.groupId = d.groupId AND (b.ownerKey IS NULL"
                + " OR b.ownerKey NOT LIKE :singleUse))")
                .setParameter("groups", groupIds)
                .setParameter("singleUse", OwnerKeys.singleUsePattern())
                .executeUpdate();
    }

    /**
     * Makes the groups that the attempt holds, reserved or in flight, dead letters with the reason (R-SPI-113), after settling the obligations
     * marked to settle on the outcome; a group left empty is gone (R-SPI-123).
     */
    public static int deadLettered(EntityManager em, String attemptId, Collection<String> groupIds, String reason, long now) {
        if (groupIds.isEmpty()) {
            return 0;
        }
        int obligations = 0;
        for (SwitchyardDispatchEntity row : held(em, attemptId, groupIds, RECLAIMABLE)) {
            if (!settleMarked(em, row, now)) {
                continue;
            }
            row.setState(DispatchState.DEAD_LETTER);
            row.setDueAt(null);
            row.setReason(code(reason));
            failing(row, now);
            obligations += (int) size(em, row.getGroupId());
        }
        em.flush();
        return obligations;
    }

    /**
     * How many groups a confirmation changed, and how many obligations it retired as applied or made dead letters (R-STA-45, R-MET-27), with the
     * groups whose ready time ran out (R-SPI-81).
     */
    public record Settled(int groups, int confirmed, int deadLettered, List<String> exhausted) {

        public static final Settled NONE = new Settled(0, 0, 0);

        public Settled {
            exhausted = List.copyOf(exhausted);
        }

        public Settled(int groups, int confirmed, int deadLettered) {
            this(groups, confirmed, deadLettered, List.of());
        }

        public Settled plus(Settled other) {
            List<String> both = new ArrayList<>(exhausted);
            both.addAll(other.exhausted);
            return new Settled(groups + other.groups, confirmed + other.confirmed, deadLettered + other.deadLettered, both);
        }
    }

    /** Retires the groups that the attempt still holds, in stable order, with a release row for each obligation (R-SPI-125). */
    public static Settled retired(EntityManager em, String attemptId, Collection<String> groupIds, long now) {
        int retired = 0;
        int confirmed = 0;
        for (String groupId : new TreeSet<>(groupIds)) {
            int obligations = retiring(em, groupId, attemptId, now);
            if (obligations >= 0) {
                retired++;
                confirmed += obligations;
            }
        }
        return new Settled(retired, confirmed, 0);
    }

    /**
     * When a group's obligations were first created, from which its ready-time budget runs (R-SPI-81), since when it has been failing, and when
     * the other cluster last returned it, from which the budget runs instead if later (R-SPI-122).
     */
    public record Progress(long createdAt, Long failedSince, Long returnedAt) {

        /** The start of the group's retry time. */
        public long retryStart() {
            return returnedAt == null ? createdAt : Math.max(createdAt, returnedAt);
        }
    }

    // the column keeps a short reason code; a longer reason is cut rather than failing the outcome's transaction
    private static String code(String reason) {
        return reason == null || reason.length() <= REASON_LENGTH ? reason : reason.substring(0, REASON_LENGTH);
    }

    /** The progress of each group that still exists. */
    public static Map<String, Progress> progress(EntityManager em, Collection<String> groupIds) {
        Map<String, Progress> progress = new TreeMap<>();
        if (groupIds.isEmpty()) {
            return progress;
        }
        for (Object[] row : em.createQuery("SELECT d.groupId, MIN(b.createdAt), d.failedSince, d.returnedAt FROM SwitchyardDispatchEntity d,"
                + " SwitchyardObligationEntity b WHERE d.groupId IN :groups AND b.groupId = d.groupId GROUP BY d.groupId, d.failedSince, d.returnedAt",
                Object[].class).setParameter("groups", groupIds).getResultList()) {
            progress.put((String) row[0], new Progress((Long) row[1], (Long) row[2], (Long) row[3]));
        }
        return progress;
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

    /**
     * Retires a group confirmed for {@code attemptId}: its obligations, owner relations and dispatch row, all in the caller's transaction, with a
     * release row for each obligation (R-SPI-125).
     */
    public static boolean retire(EntityManager em, String groupId, String attemptId, long now) {
        return retiring(em, groupId, attemptId, now) >= 0;
    }

    // the obligations of the retired group, or -1 when the attempt no longer holds it
    private static int retiring(EntityManager em, String groupId, String attemptId, long now) {
        SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, groupId, LockModeType.PESSIMISTIC_WRITE);
        if (row == null || !attemptId.equals(row.getAttemptId())) {
            return -1;
        }
        return delete(em, row, now);
    }

    /**
     * Settles the outcome of one delivered batch, the groups of {@code attemptId} in the realm (D-376): a group that {@code failures} names becomes
     * a dead letter or pending again at its due time, and every other group of the attempt in the realm retires. Members are never counted, as an
     * attempt leaves out what a logout or deletion in the same batch removed. A group that a requeue or a newer attempt holds is left alone, so a
     * stale or repeated outcome changes nothing; so is a dead letter, which waits for the administrator, also when the attempt dead-lettered it
     * without sending it. An outcome that arrives before the sender recorded the queue's acceptance settles the group all the same, and the
     * sender's later update then finds nothing. A limited retry is due again after the backoff of {@code limit}, or becomes a dead letter with its
     * reason once its ready time ran out, which the result lists.
     */
    public static Settled settle(EntityManager em, ClusterName source, String epoch, String realmId, String attemptId, Map<String, Disposition> failures,
            long now, RetryLimit limit) {
        List<String> groups = attemptGroups(em, source, epoch, realmId, attemptId);
        int settled = 0;
        int confirmed = 0;
        int deadLettered = 0;
        List<String> exhausted = new ArrayList<>();
        for (String groupId : groups) {
            SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, groupId, LockModeType.PESSIMISTIC_WRITE);
            if (row == null || !attemptId.equals(row.getAttemptId()) || row.getState() == DispatchState.DEAD_LETTER) {
                continue;
            }
            Disposition failure = failures.get(groupId);
            if (failure == null) {
                confirmed += delete(em, row, now);
            } else if (!settleMarked(em, row, now)) {
                // R-SPI-123: the failure settled everything the group still held
            } else if (failure.kind() == Disposition.Kind.LIMITED) {
                Progress progress = progress(em, List.of(groupId)).get(groupId);
                long start = progress == null ? now : progress.retryStart();
                failing(row, now);
                row.setReason(code(failure.reason()));
                if (now - Math.max(start, limit.readySince()) >= limit.maxRetryMillis()) {
                    row.setState(DispatchState.DEAD_LETTER);
                    row.setDueAt(null);
                    deadLettered += (int) size(em, groupId);
                    exhausted.add(groupId);
                } else {
                    row.setState(DispatchState.PENDING);
                    row.setDueAt(now + limit.backoff().applyAsLong(now - row.getFailedSince()));
                    row.setRetryFence(null);
                }
            } else if (failure.kind() == Disposition.Kind.DEAD_LETTER) {
                row.setState(DispatchState.DEAD_LETTER);
                row.setDueAt(null);
                row.setReason(code(failure.reason()));
                failing(row, now);
                deadLettered += (int) size(em, groupId);
            } else {
                // the controller settled the batch, so nothing of it can still apply: no fence holds its owners back
                row.setState(DispatchState.PENDING);
                row.setDueAt(failure.dueAt());
                row.setRetryFence(null);
                row.setReason(code(failure.reason()));
                failing(row, now);
            }
            settled++;
        }
        em.flush();
        return new Settled(settled, confirmed, deadLettered, exhausted);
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
     * confirmation, so it invalidates every open cut of the source in the same transaction (D-359), but it releases them as a retirement does
     * (R-SPI-125). Returns the number of obligations removed.
     */
    public static int remove(EntityManager em, ClusterName source, String epoch, String realmId, Collection<String> obligationIds, long now) {
        List<String> groups = selected(em, source, epoch, realmId, obligationIds);
        if (groups.isEmpty()) {
            return 0;
        }
        // before the groups' rows: serializes with taking a cut, so a cut either misses the removed obligations or is invalidated
        SourceCut.lockState(em);
        int count = 0;
        for (String groupId : groups) {
            SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, groupId, LockModeType.PESSIMISTIC_WRITE);
            if (row == null || obligationIds == null && row.getState() != DispatchState.DEAD_LETTER) {
                continue;
            }
            count += (int) size(em, groupId);
            delete(em, row, now);
        }
        if (count > 0) {
            SourceCut.invalidateOpen(em, source);
        }
        return count;
    }

    /** An obligation of the cluster's own outbox that an owner key of an incoming update finds (R-APL-40, R-APL-41). */
    public record OwnObligation(String ownerKey, String obligationId, String kind, String sealedItem, boolean deadLetter) {
    }

    /**
     * The cluster's own obligations of {@code kinds} in {@code epoch} that any of {@code ownerKeys} owns, in any state, with whether their group
     * is a dead letter, in one join per batch (D-388). An obligation appears once per matching owner key.
     */
    public static List<OwnObligation> ownObligations(EntityManager em, ClusterName source, String epoch, Collection<String> ownerKeys,
            Collection<String> kinds) {
        if (ownerKeys.isEmpty() || kinds.isEmpty()) {
            return List.of();
        }
        return em.createQuery("SELECT o.ownerKey, b.obligationId, b.kind, b.sealedItem, d.state FROM SwitchyardOwnerEntity o,"
                        + " SwitchyardObligationEntity b, SwitchyardDispatchEntity d WHERE o.ownerKey IN :owners AND b.obligationId = o.obligationId"
                        + " AND b.sourceCluster = :source AND b.epoch = :epoch AND b.kind IN :kinds AND d.groupId = b.groupId", Object[].class)
                .setParameter("owners", new TreeSet<>(ownerKeys))
                .setParameter("source", source)
                .setParameter("epoch", epoch)
                .setParameter("kinds", new TreeSet<>(kinds))
                .getResultList().stream()
                .map(row -> new OwnObligation((String) row[0], (String) row[1], (String) row[2], (String) row[3], row[4] == DispatchState.DEAD_LETTER))
                .toList();
    }

    /**
     * The obligations among {@code obligationIds} of the other cluster's attempt {@code attemptId} that a confirmation of this cluster's items
     * listed, each with the confirmed item that lists it (R-APL-43).
     */
    public static Map<String, String> listedAttempts(EntityManager em, ClusterName holder, String epoch, String realmId, String attemptId,
            Collection<String> obligationIds) {
        if (attemptId == null || obligationIds.isEmpty()) {
            return Map.of();
        }
        Map<String, String> listed = new TreeMap<>();
        em.createQuery("SELECT l.obligationId, l.confirmedObligationId FROM SwitchyardListedAttemptEntity l WHERE l.epoch = :epoch"
                        + " AND l.realmId = :realm AND l.attemptId = :attempt AND l.obligationId IN :ids AND l.sourceCluster = :holder", Object[].class)
                .setParameter("epoch", epoch)
                .setParameter("realm", realmId)
                .setParameter("attempt", attemptId)
                .setParameter("ids", new TreeSet<>(obligationIds))
                .setParameter("holder", holder)
                .getResultList()
                .forEach(row -> listed.putIfAbsent((String) row[0], (String) row[1]));
        return listed;
    }

    /**
     * An update obligation of the cluster's own outbox that an owner key of an applied item finds, which the item may replace (R-APL-42).
     */
    public record Replaceable(String ownerKey, String obligationId, String kind, String sealedItem, String groupId) {
    }

    /**
     * The cluster's own obligations of {@code kinds} in {@code epoch} and the realm that any of {@code ownerKeys} owns, in any state, in one join
     * per batch. An obligation appears once per matching owner key.
     */
    public static List<Replaceable> replaceable(EntityManager em, ClusterName source, String epoch, String realmId, Collection<String> ownerKeys,
            Collection<String> kinds) {
        if (ownerKeys.isEmpty() || kinds.isEmpty()) {
            return List.of();
        }
        return em.createQuery("SELECT o.ownerKey, b.obligationId, b.kind, b.sealedItem, b.groupId FROM SwitchyardOwnerEntity o,"
                        + " SwitchyardObligationEntity b WHERE o.ownerKey IN :owners AND b.obligationId = o.obligationId AND b.sourceCluster = :source"
                        + " AND b.epoch = :epoch AND b.realmId = :realm AND b.kind IN :kinds", Object[].class)
                .setParameter("owners", new TreeSet<>(ownerKeys))
                .setParameter("source", source)
                .setParameter("epoch", epoch)
                .setParameter("realm", realmId)
                .setParameter("kinds", new TreeSet<>(kinds))
                .getResultList().stream()
                .map(row -> new Replaceable((String) row[0], (String) row[1], (String) row[2], (String) row[3], (String) row[4]))
                .toList();
    }

    /**
     * What settling replaced obligations did to one group: with an open send, its attempt and the obligations marked to settle on its outcome;
     * otherwise the obligations settled.
     */
    public record Replaced(String groupId, boolean openSend, String attemptId, List<String> obligationIds) {
    }

    /**
     * Settles the named obligations of each group that have no open send, deleting them with their owner relations, and the group's dispatch row
     * once it is empty, and inserting a release row for each; marks them to settle on the outcome where the group has an open send; and makes a
     * parked group that keeps other obligations due at {@code now} (R-APL-42, R-SPI-122). Groups lock in order; obligations already gone are
     * skipped.
     */
    public static List<Replaced> settleReplaced(EntityManager em, Map<String, ? extends Collection<String>> byGroup, long now) {
        List<Replaced> replaced = new ArrayList<>();
        for (String groupId : new TreeSet<>(byGroup.keySet())) {
            SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, groupId, LockModeType.PESSIMISTIC_WRITE);
            if (row == null) {
                continue;
            }
            List<SwitchyardObligationEntity> obligations = em.createQuery("SELECT b FROM SwitchyardObligationEntity b WHERE b.groupId = :group"
                            + " AND b.obligationId IN :ids ORDER BY b.obligationId", SwitchyardObligationEntity.class)
                    .setParameter("group", groupId)
                    .setParameter("ids", new TreeSet<>(byGroup.get(groupId)))
                    .getResultList();
            if (obligations.isEmpty()) {
                continue;
            }
            List<String> ids = obligations.stream().map(SwitchyardObligationEntity::getObligationId).toList();
            if (openSend(row, now)) {
                obligations.forEach(obligation -> obligation.setSettleOnOutcome(true));
                replaced.add(new Replaced(groupId, true, row.getAttemptId(), ids));
                continue;
            }
            settleObligations(em, obligations, !row.isNoRelease(), releaseDue(row, now), now);
            if (size(em, groupId) == 0) {
                em.remove(row);
            } else if (row.getState() == DispatchState.PARKED) {
                row.setDueAt(now);
            }
            replaced.add(new Replaced(groupId, false, null, ids));
        }
        em.flush();
        return replaced;
    }

    /** What a returned attempt did to its groups in the realm (R-SPI-122). */
    public record Returned(int groups, int settled, int resent, int parked) {

        public static final Returned NONE = new Returned(0, 0, 0, 0);
    }

    /**
     * Settles a batch that the other cluster returned with {@code CROSSING_CHANGE}, the groups of {@code attemptId} in the realm that are not
     * dead letters, in stable order (R-SPI-122). It settles the obligations marked to settle on the outcome, moves the obligations that the
     * refusal does not name into a new group per group, keeping their positions, due at once the first time and with {@code backoff} after a
     * further refusal, makes a group of refused updates due with the backoff if each was listed or all that refuse it have receipts here, as its
     * next read follows what refused it, and parks the others until {@code now + refreshMillis}. Neither the wait nor the refusal counts towards
     * the retry time, which runs from the return. A stale or repeated outcome finds no group and changes nothing.
     *
     * @param only    the groups to settle, or null for all
     * @param backoff the delay before a further send, from how long the group has been failing
     */
    public static Returned returned(EntityManager em, ClusterName source, String epoch, String realmId, String attemptId, List<CrossingChange> changes,
            Collection<String> only, long now, long refreshMillis, LongUnaryOperator backoff) {
        List<String> groups = attemptGroups(em, source, epoch, realmId, attemptId).stream().filter(group -> only == null || only.contains(group)).toList();
        if (groups.isEmpty()) {
            return Returned.NONE;
        }
        Map<String, CrossingChange> named = new TreeMap<>();
        Set<String> refusing = new TreeSet<>();
        for (CrossingChange change : changes) {
            if (change != null && change.refusedObligationId() != null) {
                named.put(change.refusedObligationId(), change);
                refusing.addAll(change.refusingObligationIds());
            }
        }
        Set<String> receipts = receipts(em, source.peer(), epoch, realmId, refusing);
        int returned = 0;
        int settled = 0;
        int resent = 0;
        int parked = 0;
        for (String groupId : groups) {
            SwitchyardDispatchEntity row = em.find(SwitchyardDispatchEntity.class, groupId, LockModeType.PESSIMISTIC_WRITE);
            if (row == null || !attemptId.equals(row.getAttemptId()) || !sentBy(row)) {
                continue;
            }
            returned++;
            long before = size(em, groupId);
            if (!settleMarked(em, row, now)) {
                settled += (int) before;
                continue;
            }
            List<SwitchyardObligationEntity> members = em.createQuery("SELECT b FROM SwitchyardObligationEntity b WHERE b.groupId = :group"
                    + " ORDER BY b.groupPosition", SwitchyardObligationEntity.class).setParameter("group", groupId).getResultList();
            settled += (int) before - members.size();
            List<SwitchyardObligationEntity> refused = members.stream().filter(b -> named.containsKey(b.getObligationId())).toList();
            List<SwitchyardObligationEntity> others = members.stream().filter(b -> !named.containsKey(b.getObligationId())).toList();
            long failingSince = row.getFailedSince() == null ? now : row.getFailedSince();
            long again = now + backoff.applyAsLong(now - failingSince);
            // the first return sends what was not refused at once; a further one backs off, as it may come back again
            long unnamedAt = row.getReturnedAt() == null ? now : again;
            if (refused.isEmpty()) {
                returnAt(row, DispatchState.PENDING, unnamedAt, failingSince, now);
                resent++;
                continue;
            }
            if (!others.isEmpty()) {
                String moved = UUID.randomUUID().toString();
                short bucket = Buckets.of(moved);
                for (SwitchyardObligationEntity obligation : others) {
                    obligation.setGroupId(moved);
                    obligation.setBucket(bucket);
                }
                SwitchyardDispatchEntity split = new SwitchyardDispatchEntity();
                split.setGroupId(moved);
                split.setSourceCluster(row.getSourceCluster());
                split.setEpoch(row.getEpoch());
                split.setBucket(bucket);
                split.setNoRelease(row.isNoRelease());
                returnAt(split, DispatchState.PENDING, unnamedAt, failingSince, now);
                em.persist(split);
                resent++;
            }
            boolean followsRefusal = refused.stream().allMatch(b -> {
                CrossingChange change = named.get(b.getObligationId());
                return change.reason() == CrossingChange.Reason.LISTED
                        || !change.refusingObligationIds().isEmpty() && receipts.containsAll(change.refusingObligationIds());
            });
            if (followsRefusal) {
                returnAt(row, DispatchState.PENDING, again, failingSince, now);
                resent++;
            } else {
                returnAt(row, DispatchState.PARKED, now + refreshMillis, null, now);
                parked++;
            }
        }
        em.flush();
        return new Returned(returned, settled, resent, parked);
    }

    // the attempt's send is still open: in flight, accepted into the queue, or failed without a certain answer; a returned group is not
    private static boolean sentBy(SwitchyardDispatchEntity row) {
        return switch (row.getState()) {
            case IN_FLIGHT, QUEUED -> true;
            case PENDING -> row.getRetryFence() != null;
            default -> false;
        };
    }

    private static void returnAt(SwitchyardDispatchEntity row, DispatchState state, long dueAt, Long failedSince, long now) {
        row.setState(state);
        row.setDueAt(dueAt);
        row.setRetryFence(null);
        row.setFailedSince(failedSince);
        row.setReturnedAt(now);
        row.setReason(CROSSING_CHANGE);
    }

    // the obligations among ids that have receipts here from the other cluster
    private static Set<String> receipts(EntityManager em, ClusterName peer, String epoch, String realmId, Collection<String> ids) {
        if (ids.isEmpty()) {
            return Set.of();
        }
        return new TreeSet<>(em.createQuery("SELECT r.obligationId FROM SwitchyardReceiptEntity r WHERE r.epoch = :epoch AND r.sourceCluster = :peer"
                        + " AND r.realmId = :realm AND r.obligationId IN :ids", String.class)
                .setParameter("epoch", epoch)
                .setParameter("peer", peer)
                .setParameter("realm", realmId)
                .setParameter("ids", new TreeSet<>(ids))
                .getResultList());
    }

    /**
     * Stores the other cluster's attempts that the confirmation of this cluster's items listed, with the owner key of the confirmed item, in the
     * transaction that retires them (R-APL-43). Only items still in the outbox store their list, so a stale outcome stores nothing; a list stored
     * before is kept. Returns the number of rows stored.
     */
    public static int storeListings(EntityManager em, ClusterName holder, String epoch, String realmId, List<ApplyAnswer.Listing> listings) {
        int stored = 0;
        for (ApplyAnswer.Listing listing : listings) {
            if (listing == null || listing.obligationId() == null || listing.attempts().isEmpty()) {
                continue;
            }
            SwitchyardObligationEntity confirmed = em.find(SwitchyardObligationEntity.class, listing.obligationId());
            if (confirmed == null || confirmed.getSourceCluster() != holder || !epoch.equals(confirmed.getEpoch())
                    || !realmId.equals(confirmed.getRealmId())) {
                continue;
            }
            for (ApplyAnswer.ListedAttempt attempt : listing.attempts()) {
                if (attempt == null || attempt.attemptId() == null) {
                    continue;
                }
                for (String obligationId : new TreeSet<>(attempt.obligationIds())) {
                    String attemptId = attempt.attemptId().toString();
                    if (em.find(SwitchyardListedAttemptEntity.class, new SwitchyardListedAttemptEntity.Key(epoch, realmId, attemptId, obligationId)) != null) {
                        continue;
                    }
                    SwitchyardListedAttemptEntity row = new SwitchyardListedAttemptEntity();
                    row.setEpoch(epoch);
                    row.setRealmId(realmId);
                    row.setAttemptId(attemptId);
                    row.setObligationId(obligationId);
                    row.setSourceCluster(holder);
                    row.setConfirmedObligationId(listing.obligationId());
                    row.setOwnerKey(confirmed.getOwnerKey());
                    em.persist(row);
                    stored++;
                }
            }
        }
        em.flush();
        return stored;
    }

    /**
     * Makes the parked groups of the realm due at {@code now} that hold an obligation of any of {@code ownerKeys}, as an applied change of the
     * other cluster may be what refused them (R-SPI-122). Returns the number of groups woken.
     */
    public static int wakeParked(EntityManager em, ClusterName source, String epoch, String realmId, Collection<String> ownerKeys, long now) {
        if (ownerKeys.isEmpty()) {
            return 0;
        }
        List<String> parked = em.createQuery("SELECT DISTINCT d.groupId FROM SwitchyardOwnerEntity o, SwitchyardObligationEntity b,"
                        + " SwitchyardDispatchEntity d WHERE o.ownerKey IN :owners AND b.obligationId = o.obligationId AND b.sourceCluster = :source"
                        + " AND b.epoch = :epoch AND b.realmId = :realm AND d.groupId = b.groupId AND d.state = :parked AND d.dueAt > :now", String.class)
                .setParameter("owners", new TreeSet<>(ownerKeys))
                .setParameter("source", source)
                .setParameter("epoch", epoch)
                .setParameter("realm", realmId)
                .setParameter("parked", DispatchState.PARKED)
                .setParameter("now", now)
                .getResultList();
        if (parked.isEmpty()) {
            return 0;
        }
        return em.createQuery("UPDATE SwitchyardDispatchEntity d SET d.dueAt = :now, d.version = d.version + 1 WHERE d.groupId IN :groups"
                        + " AND d.state = :parked")
                .setParameter("now", now)
                .setParameter("groups", new TreeSet<>(parked))
                .setParameter("parked", DispatchState.PARKED)
                .executeUpdate();
    }

    /**
     * Settles the group's obligations marked to settle on its outcome, with a release unless the group never releases (D-387), and removes the
     * group once it is empty; returns whether the group remains (R-SPI-123).
     */
    private static boolean settleMarked(EntityManager em, SwitchyardDispatchEntity row, long now) {
        List<SwitchyardObligationEntity> marked = em.createQuery("SELECT b FROM SwitchyardObligationEntity b WHERE b.groupId = :group"
                + " AND b.settleOnOutcome = true ORDER BY b.obligationId", SwitchyardObligationEntity.class)
                .setParameter("group", row.getGroupId())
                .getResultList();
        if (marked.isEmpty()) {
            return true;
        }
        settleObligations(em, marked, !row.isNoRelease(), releaseDue(row, now), now);
        if (size(em, row.getGroupId()) == 0) {
            em.remove(row);
            em.flush();
            return false;
        }
        return true;
    }

    // deletes the obligations with their owner relations, inserting a release row for each, due at dueAt, if asked
    private static void settleObligations(EntityManager em, List<SwitchyardObligationEntity> obligations, boolean release, long dueAt, long now) {
        Set<String> owners = new TreeSet<>();
        List<String> ids = obligations.stream().map(SwitchyardObligationEntity::getObligationId).toList();
        for (SwitchyardObligationEntity obligation : obligations) {
            owners.addAll(owners(obligation.getOwnerKey(), obligation.getContainerKey()));
            if (release) {
                SwitchyardReleaseEntity row = new SwitchyardReleaseEntity();
                row.setObligationId(obligation.getObligationId());
                row.setSourceCluster(obligation.getSourceCluster());
                row.setEpoch(obligation.getEpoch());
                row.setRealmId(obligation.getRealmId());
                row.setRetiredAt(now);
                row.setDueAt(dueAt);
                em.persist(row);
            }
        }
        if (!owners.isEmpty()) {
            em.createQuery("DELETE FROM SwitchyardOwnerEntity o WHERE o.ownerKey IN :owners AND o.obligationId IN :obligations")
                    .setParameter("owners", owners)
                    .setParameter("obligations", ids)
                    .executeUpdate();
        }
        em.createQuery("DELETE FROM SwitchyardObligationEntity b WHERE b.obligationId IN :obligations").setParameter("obligations", ids)
                .executeUpdate();
    }

    /** The groups of the realm that the attempt holds and that are not dead letters, in ID order. */
    public static List<String> attemptGroups(EntityManager em, ClusterName source, String epoch, String realmId, String attemptId) {
        return em.createQuery("SELECT d.groupId FROM SwitchyardDispatchEntity d WHERE d.attemptId = :attempt AND d.sourceCluster = :source"
                + " AND d.epoch = :epoch AND d.state <> :dead AND EXISTS (SELECT b.obligationId FROM SwitchyardObligationEntity b"
                + " WHERE b.groupId = d.groupId AND b.realmId = :realm) ORDER BY d.groupId", String.class)
                .setParameter("attempt", attemptId)
                .setParameter("source", source)
                .setParameter("epoch", epoch)
                .setParameter("dead", DispatchState.DEAD_LETTER)
                .setParameter("realm", realmId)
                .getResultList();
    }

    // the groups that the attempt holds in one of the states, locked in ID order
    private static List<SwitchyardDispatchEntity> held(EntityManager em, String attemptId, Collection<String> groupIds, List<DispatchState> states) {
        return em.createQuery("SELECT d FROM SwitchyardDispatchEntity d WHERE d.attemptId = :attempt AND d.state IN :held"
                + " AND d.groupId IN :groups ORDER BY d.groupId", SwitchyardDispatchEntity.class)
                .setParameter("attempt", attemptId)
                .setParameter("held", states)
                .setParameter("groups", groupIds)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                .getResultList();
    }

    /**
     * Whether a copy of the group's attempt might still be applied: reserved, as the reservation's members may carry sealed items read before;
     * in flight; accepted into a queue; with an unknown outcome of only single-use items; or before its retry fence.
     */
    static boolean openSend(SwitchyardDispatchEntity row, long now) {
        return switch (row.getState()) {
            case RESERVED, IN_FLIGHT, QUEUED -> true;
            default -> row.isNoRelease() || row.getRetryFence() != null && row.getRetryFence() >= now;
        };
    }

    /**
     * The counts of the obligations of {@code source} and {@code epoch}, exact: those still to settle, in any state but a dead letter, and the
     * dead letters, with the creation time of the oldest of either and of the oldest still to settle (R-PRE-21).
     */
    public static OutboxSummary summary(EntityManager em, ClusterName source, String epoch) {
        return summary(em, source, epoch, null);
    }

    /**
     * The counts as {@link #summary(EntityManager, ClusterName, String)}, but with a {@code limit} counting the obligations and the dead letters
     * only up to one more than it, so that a refresh never recounts a large outbox (R-STA-43, D-378).
     * The obligations are counted on their own index without their state; only the dead letters look up their groups, so their cost grows
     * with the dead letters, not the backlog; a count of dead letters above the limit can exceed it by the entries of the last group. The oldest pending obligation is the oldest of the first one of each bucket whose group is not a dead
     * letter, in one query over the buckets (R-MET-29).
     */
    public static OutboxSummary summary(EntityManager em, ClusterName source, String epoch, Long limit) {
        // Hibernate needs an order for a limit in a subquery; ordering by a column the query fixes leaves the database nothing to sort
        String bound = limit == null ? "" : " LIMIT " + (Math.max(0, limit) + 1);
        long total = em.createQuery("SELECT COUNT(*) FROM (SELECT b.obligationId AS id FROM SwitchyardObligationEntity b"
                        + " WHERE b.sourceCluster = :source AND b.epoch = :epoch" + (limit == null ? "" : " ORDER BY b.sourceCluster" + bound) + ") x", Long.class)
                .setParameter("source", source)
                .setParameter("epoch", epoch)
                .getSingleResult();
        OutboxSummary.Crossings crossings = crossings(em, source, epoch, bound);
        if (total == 0) {
            return new OutboxSummary(0, 0, null, null, limit, crossings);
        }
        // counted for each dead-lettered group on the group index, so that the cost follows the dead letters and not the backlog
        Long deadLetters = em.createQuery("SELECT SUM(x.entries) FROM (SELECT (SELECT COUNT(*) FROM SwitchyardObligationEntity b WHERE b.groupId = d.groupId)"
                        + " AS entries FROM SwitchyardDispatchEntity d WHERE d.sourceCluster = :source AND d.epoch = :epoch AND d.state = :dead"
                        + (limit == null ? "" : " ORDER BY d.state" + bound) + ") x", Long.class)
                .setParameter("source", source)
                .setParameter("epoch", epoch)
                .setParameter("dead", DispatchState.DEAD_LETTER)
                .getSingleResult();
        long dead = deadLetters == null ? 0 : deadLetters;
        Long oldest = oldest(em, source, epoch, false);
        Long oldestPending = dead == 0 ? oldest : oldest(em, source, epoch, true);
        return new OutboxSummary(Math.max(0, total - dead), dead, oldest, oldestPending, limit, crossings);
    }

    // R-STA-49: each count on the leading columns of its table's key or index, bounded as the entries are
    private static OutboxSummary.Crossings crossings(EntityManager em, ClusterName source, String epoch, String bound) {
        String limited = bound.isEmpty() ? "" : " ORDER BY d.state" + bound;
        long parked = em.createQuery("SELECT COUNT(*) FROM (SELECT d.groupId AS id FROM SwitchyardDispatchEntity d WHERE d.sourceCluster = :source"
                        + " AND d.epoch = :epoch AND d.state = :parked" + limited + ") x", Long.class)
                .setParameter("source", source)
                .setParameter("epoch", epoch)
                .setParameter("parked", DispatchState.PARKED)
                .getSingleResult();
        Long oldestParked = parked == 0 ? null : em.createQuery("SELECT MIN(d.returnedAt) FROM SwitchyardDispatchEntity d WHERE d.sourceCluster = :source"
                        + " AND d.epoch = :epoch AND d.state = :parked", Long.class)
                .setParameter("source", source)
                .setParameter("epoch", epoch)
                .setParameter("parked", DispatchState.PARKED)
                .getSingleResult();
        long receipts = em.createQuery("SELECT COUNT(*) FROM (SELECT r.obligationId AS id FROM SwitchyardReceiptEntity r WHERE r.epoch = :epoch"
                        + " AND r.sourceCluster = :peer" + (bound.isEmpty() ? "" : " ORDER BY r.epoch" + bound) + ") x", Long.class)
                .setParameter("epoch", epoch)
                .setParameter("peer", source.peer())
                .getSingleResult();
        long listed = em.createQuery("SELECT COUNT(*) FROM (SELECT l.attemptId AS id FROM SwitchyardListedAttemptEntity l WHERE l.epoch = :epoch"
                        + " AND l.sourceCluster = :holder" + (bound.isEmpty() ? "" : " ORDER BY l.epoch" + bound) + ") x", Long.class)
                .setParameter("epoch", epoch)
                .setParameter("holder", source)
                .getSingleResult();
        return new OutboxSummary.Crossings(parked, oldestParked, receipts, listed);
    }

    // the epoch guard has one stripe for each bucket (Buckets.of), so it lists the buckets for a probe of each on its index
    private static Long oldest(EntityManager em, ClusterName source, String epoch, boolean pendingOnly) {
        String skipDead = pendingOnly ? " AND NOT EXISTS (SELECT 1 FROM SwitchyardDispatchEntity d WHERE d.groupId = b.groupId AND d.state = :dead)" : "";
        var query = em.createQuery("SELECT MIN(x.first) FROM (SELECT (SELECT b.createdAt FROM SwitchyardObligationEntity b"
                        + " WHERE b.sourceCluster = :source AND b.epoch = :epoch AND b.bucket = g.stripe" + skipDead
                        + " ORDER BY b.createdAt LIMIT 1) AS first FROM SwitchyardEpochGuardEntity g) x", Long.class)
                .setParameter("source", source)
                .setParameter("epoch", epoch);
        if (pendingOnly) {
            query.setParameter("dead", DispatchState.DEAD_LETTER);
        }
        return query.getSingleResult();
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

    // returns the number of obligations deleted
    // retires the group with its obligations and owner relations, releasing the obligations unless the group never releases (D-387)
    private static int delete(EntityManager em, SwitchyardDispatchEntity row, long now) {
        List<Object[]> members = em.createQuery("SELECT b.obligationId, b.ownerKey, b.containerKey, b.realmId FROM SwitchyardObligationEntity b"
                + " WHERE b.groupId = :group", Object[].class)
                .setParameter("group", row.getGroupId())
                .getResultList();
        Set<String> obligations = new TreeSet<>();
        Set<String> owners = new TreeSet<>();
        long dueAt = releaseDue(row, now);
        for (Object[] member : members) {
            obligations.add((String) member[0]);
            owners.addAll(owners((String) member[1], (String) member[2]));
            if (!row.isNoRelease()) {
                SwitchyardReleaseEntity release = new SwitchyardReleaseEntity();
                release.setObligationId((String) member[0]);
                release.setSourceCluster(row.getSourceCluster());
                release.setEpoch(row.getEpoch());
                release.setRealmId((String) member[3]);
                release.setRetiredAt(now);
                release.setDueAt(dueAt);
                em.persist(release);
            }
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
        return obligations.size();
    }

    // R-SPI-125: retiring drops the group's retry fence, so its release waits for it, as a copy of the attempt may still be applied until then
    private static long releaseDue(SwitchyardDispatchEntity row, long now) {
        return row.getRetryFence() == null ? now : Math.max(now, row.getRetryFence());
    }

    private static boolean isDue(SwitchyardDispatchEntity row, long now) {
        return WAITING.contains(row.getState()) && row.getDueAt() != null && row.getDueAt() <= now
                || RECLAIMABLE.contains(row.getState()) && row.getRetryFence() != null && row.getRetryFence() < now;
    }

    /** The candidate if it is due, or pending without any attempt yet, locked without waiting; a parked group is due at its time (R-SPI-122). */
    private static List<SwitchyardDispatchEntity> lockFresh(EntityManager em, String groupId, long now) {
        return em.createQuery("SELECT d FROM SwitchyardDispatchEntity d WHERE d.groupId = :group AND ((d.state IN :waiting AND d.dueAt <= :now)"
                + " OR (d.state = :pending AND d.attemptId IS NULL AND d.failedSince IS NULL) OR (d.state IN :reclaimable AND d.retryFence < :now))",
                SwitchyardDispatchEntity.class)
                .setParameter("group", groupId)
                .setParameter("waiting", WAITING)
                .setParameter("pending", DispatchState.PENDING)
                .setParameter("reclaimable", RECLAIMABLE)
                .setParameter("now", now)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                .setHint(LOCK_TIMEOUT, SKIP_LOCKED)
                .getResultList();
    }

    private static List<SwitchyardDispatchEntity> lockDue(EntityManager em, Collection<String> groupIds, long now, int limit) {
        return em.createQuery("SELECT d FROM SwitchyardDispatchEntity d WHERE d.groupId IN :groups AND ((d.state IN :waiting AND d.dueAt <= :now)"
                + " OR (d.state IN :reclaimable AND d.retryFence < :now)) ORDER BY d.groupId", SwitchyardDispatchEntity.class)
                .setParameter("groups", groupIds)
                .setParameter("waiting", WAITING)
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

    /**
     * The owners among {@code owners} with outstanding work outside {@code claimed} that a send must not pass: an attempt in flight or unanswered
     * before its fence, as the destination may still apply it, or an acceptance into a queue. A failed attempt that nothing of can apply later
     * has no fence and does not block, as a later send carries the current state and the user of each session it carries (R-SPI-90). An
     * acceptance into the same queue {@code incarnation} does not block a send through it on the proxy route, which a direct send never takes. A
     * reservation that was never sent does not block, as the send re-reads the current state (T-408); a dead letter does not either (R-SPI-113).
     */
    private static Set<String> blockedOwners(EntityManager em, ClusterName source, String epoch, Set<String> owners, Set<String> claimed, long now,
            CaptureRoute route, String incarnation) {
        if (owners.isEmpty()) {
            return Set.of();
        }
        boolean sameQueue = route == CaptureRoute.PROXY && incarnation != null;
        var query = em.createQuery("SELECT DISTINCT o.ownerKey FROM SwitchyardOwnerEntity o, SwitchyardObligationEntity b,"
                + " SwitchyardDispatchEntity d WHERE o.ownerKey IN :owners AND b.obligationId = o.obligationId AND b.sourceCluster = :source"
                + " AND b.epoch = :epoch AND d.groupId = b.groupId AND d.groupId NOT IN :claimed AND ((d.state = :inFlight AND d.retryFence >= :now)"
                + " OR (d.state = :pending AND d.attemptId IS NOT NULL AND d.retryFence >= :now)"
                + (sameQueue ? " OR (d.state = :queued AND (d.incarnation IS NULL OR d.incarnation <> :incarnation)))" : " OR d.state = :queued)"),
                String.class);
        if (sameQueue) {
            query.setParameter("incarnation", incarnation);
        }
        return new TreeSet<>(query
                .setParameter("owners", owners)
                .setParameter("source", source)
                .setParameter("epoch", epoch)
                .setParameter("claimed", claimed)
                .setParameter("inFlight", DispatchState.IN_FLIGHT)
                .setParameter("pending", DispatchState.PENDING)
                .setParameter("queued", DispatchState.QUEUED)
                .setParameter("now", now)
                .getResultList());
    }

    /**
     * The single-use owners among {@code owners} for which a group recorded before {@code candidate}'s obligation of that owner, by creation time
     * and then group ID, is still pending, reserved, in flight or parked: a put and its removal are sealed, so the later one must not pass the earlier one
     * (R-SPI-121). An earlier group accepted into a queue blocks under {@link #blockedOwners}, and a dead letter does not block.
     */
    private static Set<String> earlierSingleUse(EntityManager em, ClusterName source, String epoch, String candidate, Set<String> owners) {
        Set<String> singleUse = new TreeSet<>();
        owners.stream().filter(OwnerKeys::isSingleUse).forEach(singleUse::add);
        if (singleUse.isEmpty()) {
            return Set.of();
        }
        return new TreeSet<>(em.createQuery("SELECT DISTINCT o.ownerKey FROM SwitchyardObligationEntity b, SwitchyardOwnerEntity o,"
                + " SwitchyardObligationEntity e, SwitchyardDispatchEntity d WHERE b.groupId = :candidate AND b.ownerKey IN :owners"
                + " AND o.ownerKey = b.ownerKey AND e.obligationId = o.obligationId AND e.sourceCluster = :source AND e.epoch = :epoch"
                + " AND e.groupId <> :candidate AND d.groupId = e.groupId AND d.state IN :open"
                + " AND (e.createdAt < b.createdAt OR (e.createdAt = b.createdAt AND e.groupId < b.groupId))", String.class)
                .setParameter("candidate", candidate)
                .setParameter("owners", singleUse)
                .setParameter("source", source)
                .setParameter("epoch", epoch)
                .setParameter("open", List.of(DispatchState.PENDING, DispatchState.RESERVED, DispatchState.IN_FLIGHT, DispatchState.PARKED))
                .getResultList());
    }

    /**
     * The groups among {@code groupIds} with an update that an end recorded before it in another group covers while the end is not confirmed, in
     * any state, a dead letter included: a user or session created again under the ID of one that ended must reach the other cluster after the
     * end (R-SPI-124). A deletion covers the user and its sessions, a sign-out its session in its form, a removal its single-use key.
     */
    private static Set<String> heldByEnds(EntityManager em, ClusterName source, String epoch, Collection<String> groupIds) {
        if (groupIds.isEmpty()) {
            return Set.of();
        }
        Set<String> held = new TreeSet<>();
        // an obligation's owners are its owner and container keys, so they join on the owner table's key, not by a scan of it (D-405)
        em.createQuery("SELECT b.groupId, b.kind, b.sealedItem, e.kind, e.sealedItem FROM SwitchyardObligationEntity b,"
                        + " SwitchyardOwnerEntity oe, SwitchyardObligationEntity e WHERE b.groupId IN :groups AND b.kind IN :updates"
                        + " AND (oe.ownerKey = b.ownerKey OR oe.ownerKey = b.containerKey) AND e.obligationId = oe.obligationId"
                        + " AND e.ownerKey = oe.ownerKey AND e.kind IN :ends AND e.sourceCluster = :source AND e.epoch = :epoch"
                        + " AND e.groupId <> b.groupId AND (e.createdAt < b.createdAt OR (e.createdAt = b.createdAt AND e.groupId < b.groupId))",
                Object[].class)
                .setParameter("groups", new TreeSet<>(groupIds))
                .setParameter("updates", UPDATE_KINDS)
                .setParameter("ends", END_KINDS)
                .setParameter("source", source)
                .setParameter("epoch", epoch)
                .getResultList()
                .forEach(row -> {
                    if (endCovers((String) row[3], (String) row[4], (String) row[1], (String) row[2])) {
                        held.add((String) row[0]);
                    }
                });
        return held;
    }

    // the owner keys already matched; a sign-out covers only a sync of its form, and an unreadable form counts as the same
    private static boolean endCovers(String endKind, String endSealed, String updateKind, String updateSealed) {
        return switch (endKind) {
            case UserDelete.TYPE -> !SingleUsePut.TYPE.equals(updateKind);
            case SessionLogout.TYPE -> {
                if (!SessionSync.TYPE.equals(updateKind)) {
                    yield false;
                }
                Boolean end = OutboxEntries.offline(endKind, endSealed);
                Boolean update = OutboxEntries.offline(updateKind, updateSealed);
                yield end == null || update == null || end.equals(update);
            }
            case SingleUseRemove.TYPE -> SingleUsePut.TYPE.equals(updateKind);
            default -> false;
        };
    }

    static Set<String> owners(String ownerKey, String containerKey) {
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
