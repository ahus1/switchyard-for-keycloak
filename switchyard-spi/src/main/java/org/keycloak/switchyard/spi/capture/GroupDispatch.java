// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.ApplyAnswer;
import org.keycloak.switchyard.common.BatchSummary;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CrossingChange;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.FederatedUserUpsert;
import org.keycloak.switchyard.common.MissingReference;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserUpsert;
import org.keycloak.switchyard.spi.ItemCipher;
import org.keycloak.switchyard.spi.outbox.OutboxEntries;
import org.keycloak.switchyard.spi.outbox.OwnerKeys;
import org.keycloak.switchyard.spi.store.DispatchStore;

/**
 * One attempt of the common dispatch path for a recorded group, live after its commit or by the relay: reserve the group with the due groups
 * that share an owner, recheck and mark the attempt in flight under the race guard, read the snapshots, send, and record the outcome for this
 * attempt only (R-SPI-76, R-SPI-77, R-SPI-89, R-SPI-90, R-SPI-102, R-SPI-109, R-SPI-110, R-SPI-111).
 */
public final class GroupDispatch {

    private static final Logger LOG = Logger.getLogger(GroupDispatch.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    static final long FIRST_BACKOFF_MILLIS = 100;
    static final long MAX_BACKOFF_MILLIS = 60_000;
    static final String UNREADABLE = "unreadable";
    static final String NOT_SENT = "not sent";
    static final String NO_ANSWER = "no answer";
    static final String PROXY_FAILED = "proxy failed";
    static final String EXHAUSTED = "ready time exhausted";
    static final String GUARD_BUSY = "the race guard's lock was not taken in time";
    private static final int RETURNED = 4;

    /** Who attempts: the live dispatch after the commit, or the relay. */
    public enum Origin {
        LIVE,
        RELAY
    }

    /**
     * How long an attempt may wait for the guard's lock and for the exchange: the live dispatch bounds each on its own, from the claim and
     * from the mark; the relay bounds both together from the claim (R-SPI-80).
     */
    public record Budget(long lockMillis, long sendMillis, boolean shared) {

        public static Budget live(Duration dispatchTimeout) {
            return new Budget(dispatchTimeout.toMillis(), dispatchTimeout.toMillis(), false);
        }

        public static Budget relay(Duration outboxSendTimeout) {
            return new Budget(outboxSendTimeout.toMillis(), outboxSendTimeout.toMillis(), true);
        }
    }

    /** The fixed settings of a node; a parked group is sent again once per {@code refreshMillis} (R-SPI-122). */
    public record Settings(ClusterName source, String sourceVersion, long windowMillis, long skewMillis, int claimLimit, long maxRetryMillis,
            long refreshMillis, Budget live, Budget relay) {
    }

    /** Runs work in a transaction of its own, committed before it returns, also from within the guard's transaction. */
    public interface Transactions {
        <T> T call(Function<EntityManager, T> work);
    }

    /** The current state under the guard's locks; an entity that is gone reads as its removal. */
    public interface Snapshots {
        String realmName();

        /** A user's item, or a {@code USER_DELETE} if it is gone. */
        SwitchyardPayload user(String userId);

        /** A session's item, or a {@code SESSION_LOGOUT} if it is gone. */
        SwitchyardPayload session(String sessionId, String userId, boolean offline);
    }

    /** The race guard of one realm. */
    public interface Guarded {
        /**
         * Runs the work under the locks of the users and sessions; returns {@code false} if they were not taken by {@code deadlineMillis}, and
         * {@code true} without running the work if the realm is gone.
         */
        boolean run(String realmId, Set<String> users, Set<String> sessions, long deadlineMillis, Consumer<Snapshots> work);
    }

    /**
     * Sends a batch; {@code deadline} goes into {@code Switchyard-Apply-By} on the direct route and {@code Switchyard-Accept-By} on the proxy
     * route, as does {@code expectedQueue} into {@code Switchyard-Queue-Id}; never throws.
     */
    public interface Sender {
        Answer send(Origin origin, CaptureRoute route, SwitchyardBatch batch, long deadline, long timeoutMillis, String expectedQueue,
                List<String> traceparents);
    }

    /** The controller's target queue as the last node report named it (R-SPI-115). */
    @FunctionalInterface
    public interface QueueView {
        /** The incarnation ID of the target queue, or {@code null} before a node report named one. */
        String current();

        /** The controller named {@code named} instead of the expected queue, or none is known: a hint to ask a node report, never authority. */
        default void refresh(String named) {
        }

        /**
         * When a group lost with an older queue may be sent again: once the controller's last delivery from that queue has timed out, which is the
         * time this node saw the current queue plus the controller's request timeout (D-387).
         */
        default long lostFence(long now) {
            return now;
        }
    }

    /**
     * The destination's answer: its status and, from the proxy, the outcome and queue; {@code status} is {@code -1} without an answer, and
     * {@code sent} is {@code false} if no byte left this node, as without a destination. A direct {@code 409 CROSSING_CHANGE} carries the
     * refused updates (R-SPI-122), a direct {@code 409 missing_reference} the object that the other cluster lacks (R-SPI-127), and a direct
     * confirmation the target's lists per applied item (R-APL-43).
     */
    public record Answer(int status, DeliveryOutcome outcome, String queueId, String reason, boolean sent, List<CrossingChange> crossing,
            List<ApplyAnswer.Listing> listed, MissingReference missing) {

        public Answer {
            crossing = crossing == null ? List.of() : List.copyOf(crossing);
            listed = listed == null ? List.of() : List.copyOf(listed);
        }

        public Answer(int status, DeliveryOutcome outcome, String queueId, String reason, boolean sent, List<CrossingChange> crossing,
                List<ApplyAnswer.Listing> listed) {
            this(status, outcome, queueId, reason, sent, crossing, listed, null);
        }

        public static Answer none(String reason) {
            return new Answer(-1, null, null, reason, true, null, null);
        }

        public static Answer unsent(String reason) {
            return new Answer(-1, null, null, reason, false, null, null);
        }

        /** Whether the other cluster returned the batch, as some of its updates cross its own changes (R-SPI-122). */
        boolean returned() {
            return status == 409 && !crossing.isEmpty();
        }

        /** Whether the other cluster refused the batch as it lacks an object that an item names (R-SPI-127). */
        boolean missingReference() {
            return status == 409 && crossing.isEmpty() && missing != null;
        }

        boolean acknowledged() {
            return status / 100 == 2;
        }
    }

    /** Since when the route's destination has been ready without a break, or now if it is not; time before it is not charged (R-SPI-81). */
    public interface Readiness {
        long readySince(CaptureRoute route);
    }

    /** Points where a test stops the process; production passes a barrier that does nothing. */
    public enum Point {
        RESERVED,
        MARKED,
        ANSWERED
    }

    /** A held direct gate, released once. */
    public interface Held extends AutoCloseable {
        @Override
        void close();
    }

    /** The node's direct gate, held while an attempt reads the route and claims its group (R-PRX-111, T-430). */
    public interface Gate {
        Held hold();
    }

    public interface Barrier {
        void at(Point point);
    }

    /** What an attempt did. */
    public enum Kind {
        /** Not recording, so there was nothing to claim. */
        IDLE,
        /** On the proxy route before a node report named the target queue, so nothing was claimed (R-SPI-115). */
        NO_QUEUE,
        /** The claim was refused. */
        REFUSED,
        /** Released before any I/O, keeping what the groups held before. */
        CANCELLED,
        /** Confirmed and retired. */
        DELIVERED,
        /** Accepted into the controller's queue. */
        QUEUED,
        /** Returned by the other cluster: settled, sent again or parked (R-SPI-122). */
        RETURNED,
        /** Failed, due again later. */
        FAILED,
        /** Dead letters. */
        DEAD_LETTERED
    }

    public record Result(Kind kind, DispatchStore.Refusal refusal, String attemptId, List<String> groupIds, String reason) {
    }

    private final Settings settings;
    private final ItemCipher cipher;
    private final Supplier<CaptureRecord> view;
    private final QueueView queue;
    private final Readiness readiness;
    private final Transactions transactions;
    private final Guarded guarded;
    private final Sender sender;
    private final LongSupplier clock;
    private final Barrier barrier;
    private final Gate gate;
    private final ObligationCounter counter;

    public GroupDispatch(Settings settings, ItemCipher cipher, Supplier<CaptureRecord> view, QueueView queue, Readiness readiness,
            Transactions transactions, Guarded guarded, Sender sender, LongSupplier clock, Barrier barrier, Gate gate, ObligationCounter counter) {
        this.settings = settings;
        this.cipher = cipher;
        this.view = view;
        this.queue = queue;
        this.readiness = readiness;
        this.transactions = transactions;
        this.guarded = guarded;
        this.sender = sender;
        this.clock = clock;
        this.barrier = barrier;
        this.gate = gate;
        this.counter = counter;
    }

    /**
     * Attempts the group; a crash barrier's exception passes through, leaving what the store holds at that point. It reads the route and
     * claims the group under the node's direct gate, so a direct attempt either holds its durable fence before the node leaves the direct
     * route or starts on the proxy route.
     */
    public Result attempt(String groupId, Origin origin) {
        Started started;
        try (Held held = gate.hold()) {
            started = claim(groupId, origin);
        }
        if (started.ended() != null) {
            return started.ended();
        }
        barrier.at(Point.RESERVED);
        return started.attempt().run();
    }

    /** A claim's result: the attempt that holds the group, or why none started. */
    private record Started(Attempt attempt, Result ended) {
        static Started of(Result ended) {
            return new Started(null, ended);
        }
    }

    private Started claim(String groupId, Origin origin) {
        CaptureRecord record = view.get();
        if (record == null || record.state() != CaptureState.RECORDING || record.recordingEpoch() == null) {
            return Started.of(new Result(Kind.IDLE, null, null, List.of(groupId), "not recording"));
        }
        CaptureRoute route = record.route();
        String epoch = record.recordingEpoch();
        // R-SPI-76: a queue acceptance lets a send through the same queue pass, never a direct send
        String incarnation = route == CaptureRoute.PROXY ? queue.current() : null;
        if (route == CaptureRoute.PROXY && incarnation == null) {
            queue.refresh(null);
            return Started.of(new Result(Kind.NO_QUEUE, null, null, List.of(groupId), "no node report named the controller's queue yet"));
        }
        Budget budget = origin == Origin.LIVE ? settings.live() : settings.relay();
        long start = clock.getAsLong();
        long lockDeadline = start + budget.lockMillis();
        long sendBound = budget.shared() ? start + budget.sendMillis() : lockDeadline + budget.sendMillis();
        // R-SPI-90: covers the latest mark the lock budget allows, so the reservation outlives any deadline the send can carry
        long reservationFence = Math.max(lockDeadline + settings.windowMillis() + settings.skewMillis(), sendBound);
        DispatchStore.ClaimResult claimed = transactions.call(em -> DispatchStore.claim(em, groupId, settings.source(), epoch, start,
                reservationFence, route, incarnation, settings.claimLimit(), origin == Origin.LIVE));
        if (claimed.refusal() != null) {
            return Started.of(new Result(Kind.REFUSED, claimed.refusal(), null, List.of(groupId), claimed.refusal().name()));
        }
        return new Started(new Attempt(claimed.claim(), origin, route, epoch, incarnation, budget, start, lockDeadline), null);
    }

    private enum Part {
        USER,
        SESSION,
        SEALED
    }

    private record Parsed(DispatchStore.Member member, Part part, OutboxEntries.Snapshot snapshot, SwitchyardItem item,
            WriterCapture.SealedHeader header, SwitchyardPayload payload) {
    }

    private final class Attempt {

        private final DispatchStore.Claim reserved;
        private final Origin origin;
        private final CaptureRoute route;
        private final String epoch;
        private final String incarnation;
        private final Budget budget;
        private final long start;
        private final long lockDeadline;
        private DispatchStore.Claim claim;
        private boolean marked;
        private long deadline;
        private long sendDeadline;
        private long fence;
        private Set<String> dependencies = Set.of();
        private List<Parsed> parsed = List.of();
        private final Map<String, String> realmNames = new HashMap<>();

        private Attempt(DispatchStore.Claim reserved, Origin origin, CaptureRoute route, String epoch, String incarnation, Budget budget, long start,
                long lockDeadline) {
            this.reserved = reserved;
            this.origin = origin;
            this.claim = reserved;
            this.route = route;
            this.epoch = epoch;
            this.incarnation = incarnation;
            this.budget = budget;
            this.start = start;
            this.lockDeadline = lockDeadline;
        }

        private Result run() {
            List<DispatchStore.Member> members = transactions.call(em -> DispatchStore.members(em, reserved.groupIds()));
            Map<String, String> unreadable = new TreeMap<>();
            Map<String, List<Parsed>> byRealm = new TreeMap<>();
            for (DispatchStore.Member member : members) {
                try {
                    byRealm.computeIfAbsent(member.realmId(), id -> new ArrayList<>()).add(parse(member));
                } catch (IllegalArgumentException | ItemCipher.AuthenticationException | ItemCipher.UnknownTypeException e) {
                    unreadable.putIfAbsent(member.groupId(), "obligation " + member.obligationId() + " cannot be read: " + e.getMessage());
                }
            }
            if (!unreadable.isEmpty()) {
                // R-SPI-113: a group that can never be sent does not hold the others back
                long now = clock.getAsLong();
                unreadable.forEach((group, reason) -> {
                    counter.deadLettered(transactions.call(em -> DispatchStore.deadLettered(em, reserved.attemptId(), List.of(group), UNREADABLE, now)));
                    LOG.errorf("The dispatch group %s is a dead letter: %s; fix the cause, then requeue or remove it", group, reason);
                });
                List<String> remaining = reserved.groupIds().stream().filter(group -> !unreadable.containsKey(group)).toList();
                if (remaining.isEmpty()) {
                    return result(Kind.DEAD_LETTERED, String.join("; ", unreadable.values()));
                }
                claim = new DispatchStore.Claim(reserved.attemptId(), remaining, reserved.owners(), reserved.fence(), reserved.priors());
                byRealm.values().forEach(parts -> parts.removeIf(part -> unreadable.containsKey(part.member().groupId())));
                byRealm.values().removeIf(List::isEmpty);
            }
            parsed = byRealm.values().stream().flatMap(List::stream).toList();
            // a realm maps to null when it had nothing left to send, and is missing when the attempt stopped before it
            Map<String, Answer> answers = new HashMap<>();
            for (Map.Entry<String, List<Parsed>> realm : byRealm.entrySet()) {
                String[] cancelled = {null};
                boolean[] ran = {false};
                Answer[] answer = {null};
                boolean locked = guarded.run(realm.getKey(), users(realm.getValue()), sessions(realm.getValue()), lockDeadline, snapshots -> {
                    ran[0] = true;
                    if (!marked) {
                        cancelled[0] = mark();
                        if (cancelled[0] != null) {
                            return;
                        }
                    }
                    SwitchyardBatch batch = batch(snapshots, realm.getValue());
                    realmNames.put(realm.getKey(), batch.realm());
                    answer[0] = batch.items().isEmpty() ? null
                            : sender.send(origin, route, batch, deadline, Math.max(0, sendDeadline - clock.getAsLong()), incarnation,
                                    traceparents(realm.getValue()));
                    if (answer[0] != null && delivered(answer[0])) {
                        LOG.debugf("Dispatched %s", BatchSummary.of(batch.batchId(), batch.realm(), batch.items()));
                    }
                    barrier.at(Point.ANSWERED);
                });
                if (cancelled[0] != null) {
                    return cancel(cancelled[0]);
                }
                if (!locked) {
                    if (!marked) {
                        return cancel("the race guard's lock was not taken in time");
                    }
                    answers.put(realm.getKey(), Answer.unsent("the race guard's lock was not taken in time"));
                    break;
                }
                // a realm that is gone has nothing left to send; neither has a batch whose items all left
                answers.put(realm.getKey(), ran[0] ? answer[0] : null);
                if (answer[0] != null && !delivered(answer[0])) {
                    break;
                }
            }
            Map<String, Set<String>> realmsOf = new HashMap<>();
            for (Parsed part : parsed) {
                realmsOf.computeIfAbsent(part.member().groupId(), k -> new TreeSet<>()).add(part.member().realmId());
            }
            return outcome(answers, realmsOf);
        }

        // R-SPI-76, R-SPI-90: under the guard and before any I/O, so a later sender sees the attempt until it resolves or its fence expires
        private String mark() {
            long now = clock.getAsLong();
            if (now > lockDeadline) {
                return "the lock budget ran out";
            }
            CaptureRecord record = view.get();
            if (record == null || record.state() != CaptureState.RECORDING || record.route() != route || !epoch.equals(record.recordingEpoch())) {
                return "the route or the recording epoch changed";
            }
            long by = now + settings.windowMillis();
            long until = budget.shared() ? start + budget.sendMillis() : now + budget.sendMillis();
            long actual = Math.max(by + settings.skewMillis(), until);
            Set<String> users = sessionUsers();
            AtomicReference<Set<String>> outstanding = new AtomicReference<>(Set.of());
            DispatchStore.Refusal refusal = transactions.call(em -> {
                DispatchStore.Refusal found = DispatchStore.recheck(em, claim, settings.source(), epoch, route, incarnation, now);
                if (found != null) {
                    return found;
                }
                outstanding.set(DispatchStore.outstanding(em, settings.source(), epoch, users, claim.groupIds()));
                return DispatchStore.markInFlight(em, claim, actual) ? null : DispatchStore.Refusal.BUSY;
            });
            if (refusal != null) {
                return "the recheck refused it: " + refusal;
            }
            dependencies = outstanding.get();
            marked = true;
            deadline = by;
            sendDeadline = until;
            fence = actual;
            barrier.at(Point.MARKED);
            return null;
        }

        // the users of the claim's sessions, whose own groups outside the claim may not have reached the destination yet
        private Set<String> sessionUsers() {
            Set<String> keys = new TreeSet<>();
            for (Parsed part : parsed) {
                if (part.part() == Part.SESSION) {
                    keys.add(OwnerKeys.user(part.snapshot().userId()));
                }
            }
            return keys;
        }

        // R-SPI-90: without a fence of its own; a prior fence and a later prior due time stay
        private Result cancel(String reason) {
            long dueAt = clock.getAsLong() + FIRST_BACKOFF_MILLIS;
            transactions.call(em -> DispatchStore.cancel(em, claim, dueAt));
            return result(Kind.CANCELLED, reason);
        }

        /**
         * An acceptance that committed after a node report replaced its queue may be behind that queue's sweep: it becomes due again, as the
         * sweep would have made it (R-SPI-107).
         */
        private void recheck(Map<String, List<String>> queued, long now) {
            String current = queue.current();
            List<String> obsolete = queued.entrySet().stream()
                    .filter(accepted -> current != null && !current.equals(accepted.getKey()))
                    .flatMap(accepted -> accepted.getValue().stream())
                    .toList();
            if (!obsolete.isEmpty()) {
                long fence = queue.lostFence(now);
                transactions.call(em -> DispatchStore.rescheduleObsolete(em, obsolete, current, fence));
            }
        }

        // D-376: each realm's batch settles its own groups; a group spanning realms takes the worst of their answers
        private Result outcome(Map<String, Answer> answers, Map<String, Set<String>> realmsOf) {
            long now = clock.getAsLong();
            String attemptId = claim.attemptId();
            Answer notReached = Answer.unsent("an earlier realm's batch of the attempt was not delivered");
            List<String> applied = new ArrayList<>();
            List<String> returned = new ArrayList<>();
            Map<String, List<String>> queued = new LinkedHashMap<>();
            Map<Answer, List<String>> failed = new LinkedHashMap<>();
            for (String group : claim.groupIds()) {
                Answer worst = null;
                for (String realm : realmsOf.getOrDefault(group, Set.of())) {
                    Answer answer = answers.containsKey(realm) ? answers.get(realm) : notReached;
                    if (rank(answer) > rank(worst)) {
                        worst = answer;
                    }
                }
                if (worst == null || rank(worst) == 1) {
                    // R-SPI-103: a direct 2xx and an immediate applied confirm every obligation of the realm's batch
                    applied.add(group);
                } else if (rank(worst) == 2) {
                    // R-SPI-77: accepted is not confirmed; the outcome callback settles it
                    queued.computeIfAbsent(worst.queueId(), k -> new ArrayList<>()).add(group);
                } else if (rank(worst) == RETURNED) {
                    returned.add(group);
                } else {
                    failed.computeIfAbsent(worst, k -> new ArrayList<>()).add(group);
                }
            }
            DispatchStore.Settled listedRetiring = DispatchStore.Settled.NONE;
            List<String> listing = answers.entrySet().stream()
                    .filter(answer -> answer.getValue() != null && rank(answer.getValue()) == 1 && !answer.getValue().listed().isEmpty())
                    .map(Map.Entry::getKey)
                    .toList();
            for (int i = 0; i < listing.size(); i++) {
                String realm = listing.get(i);
                List<String> later = listing.subList(i + 1, listing.size());
                List<String> groups = applied.stream().filter(group -> realmsOf.getOrDefault(group, Set.of()).contains(realm)).toList();
                // a group spanning realms retires with the list of its last realm, so the earlier realms' lists find their items
                List<String> retiring = groups.stream().filter(group -> later.stream().noneMatch(realmsOf.getOrDefault(group, Set.of())::contains)).toList();
                DispatchStore.Settled retired = retireListed(realm, answers.get(realm).listed(), retiring, now);
                if (retired == null) {
                    // the copy sent again gets the list that the target stored with its receipts
                    applied.removeAll(groups);
                    failed.computeIfAbsent(Answer.unsent(GUARD_BUSY), k -> new ArrayList<>()).addAll(groups);
                } else {
                    applied.removeAll(retiring);
                    listedRetiring = listedRetiring.plus(retired);
                }
            }
            DispatchStore.Settled listedRetired = listedRetiring;
            for (Map.Entry<String, Answer> answer : answers.entrySet()) {
                if (answer.getValue() == null || rank(answer.getValue()) != RETURNED) {
                    continue;
                }
                List<String> groups = returned.stream().filter(group -> realmsOf.getOrDefault(group, Set.of()).contains(answer.getKey())).toList();
                if (groups.isEmpty()) {
                    continue;
                }
                if (!settleReturned(answer.getKey(), answer.getValue().crossing(), groups, now)) {
                    // a certain failure, so the copy sent again with the backoff gets the refusal again
                    failed.computeIfAbsent(Answer.unsent(GUARD_BUSY), k -> new ArrayList<>()).addAll(groups);
                    returned.removeAll(groups);
                }
            }
            List<String> rejected = new ArrayList<>();
            Map<Answer, List<String>> expired = new LinkedHashMap<>();
            Map<Answer, List<String>> retry = new LinkedHashMap<>();
            Map<Answer, Long> due = new HashMap<>();
            List<String> unknown = new ArrayList<>();
            if (!failed.isEmpty()) {
                List<String> failing = failed.values().stream().flatMap(List::stream).toList();
                Map<String, DispatchStore.Progress> progress = transactions.call(em -> DispatchStore.progress(em, failing));
                long readySince = readiness.readySince(route);
                failed.forEach((failure, groups) -> {
                    if (failure.status() == 422) {
                        // D-372: the destination can never accept the batch; retrying it would only hold its owners back
                        rejected.addAll(groups);
                        LOG.errorf("The dispatch groups %s are dead letters: %s; fix the cause, then requeue or remove them", groups, failure.reason());
                        return;
                    }
                    if (uncertain(failure)) {
                        unknown.addAll(groups);
                    }
                    long failingSince = now;
                    for (String group : groups) {
                        DispatchStore.Progress p = progress.get(group);
                        if (p == null) {
                            continue;
                        }
                        if (now - Math.max(p.retryStart(), readySince) >= settings.maxRetryMillis()) {
                            expired.computeIfAbsent(failure, k -> new ArrayList<>()).add(group);
                        } else {
                            retry.computeIfAbsent(failure, k -> new ArrayList<>()).add(group);
                            failingSince = Math.min(failingSince, p.failedSince() == null ? now : p.failedSince());
                        }
                    }
                    long retryAt = now + backoff(now - failingSince);
                    // R-SPI-90: the destination may still apply a batch it did not answer until its deadline
                    due.put(failure, uncertain(failure) ? Math.max(retryAt, fence) : retryAt);
                });
            }
            DispatchStore.Settled settled = transactions.call(em -> {
                DispatchStore.Settled retired = applied.isEmpty() ? DispatchStore.Settled.NONE : DispatchStore.retired(em, attemptId, applied, now);
                int deadLettered = 0;
                for (Map.Entry<String, List<String>> accepted : queued.entrySet()) {
                    DispatchStore.queued(em, attemptId, accepted.getValue(), accepted.getKey());
                }
                for (Map.Entry<Answer, List<String>> failing : failed.entrySet()) {
                    List<String> rejectedHere = failing.getValue().stream().filter(rejected::contains).toList();
                    if (!rejectedHere.isEmpty()) {
                        deadLettered += DispatchStore.deadLettered(em, attemptId, rejectedHere, code(failing.getKey()), now);
                    }
                }
                for (Map.Entry<Answer, List<String>> retrying : retry.entrySet()) {
                    DispatchStore.failed(em, attemptId, retrying.getValue(), due.get(retrying.getKey()), code(retrying.getKey()), now,
                            uncertain(retrying.getKey()));
                }
                for (Map.Entry<Answer, List<String>> exhausted : expired.entrySet()) {
                    // R-SPI-127: a missing reference keeps its reason, which tells what to create
                    deadLettered += DispatchStore.deadLettered(em, attemptId, exhausted.getValue(),
                            exhausted.getKey().missingReference() ? code(exhausted.getKey()) : EXHAUSTED, now);
                }
                DispatchStore.noRelease(em, unknown);
                return retired.plus(listedRetired).plus(new DispatchStore.Settled(0, 0, deadLettered));
            });
            // R-STA-45, R-MET-27: counted once its transaction committed
            counter.confirmed(epoch, settled.confirmed());
            counter.deadLettered(settled.deadLettered());
            recheck(queued, now);
            for (Answer failure : failed.keySet()) {
                if (failure.queueId() != null && !failure.queueId().equals(incarnation)) {
                    // R-SPI-115: the groups retry with backoff and recheck their order then; the named queue is only a hint
                    queue.refresh(failure.queueId());
                }
            }
            if (failed.isEmpty()) {
                return result(!returned.isEmpty() ? Kind.RETURNED : queued.isEmpty() ? Kind.DELIVERED : Kind.QUEUED, null);
            }
            Answer failure = failed.keySet().iterator().next();
            String reason = reason(failure);
            retry.forEach((answer, groups) -> {
                LOG.debugf("The dispatch attempt %s for groups %s failed: %s", attemptId, groups, reason(answer));
                if (answer.missingReference()) {
                    String realm = answers.entrySet().stream().filter(e -> e.getValue() == answer).map(e -> realmNames.get(e.getKey())).findFirst().orElse(null);
                    groups.forEach(group -> counter.missingReference(group, realm, answer.missing(), settings.source().peer()));
                }
            });
            expired.forEach((answer, groups) -> LOG.errorf("The dispatch groups %s are dead letters after %s of failures: %s; fix the cause, then requeue"
                    + " or remove them", groups, Duration.ofMillis(settings.maxRetryMillis()), reason(answer)));
            return result(retry.isEmpty() ? Kind.DEAD_LETTERED : Kind.FAILED, reason);
        }

        // nothing to send or applied, accepted into the queue, refused for a missing reference, returned by the other cluster, failed, rejected
        // for good; a returned crossing outranks a missing reference, so a group refused for both settles by R-SPI-122 (R-SPI-127)
        private int rank(Answer answer) {
            if (answer == null) {
                return 0;
            }
            if (delivered(answer)) {
                return route == CaptureRoute.PROXY && answer.outcome() == DeliveryOutcome.QUEUED ? 2 : 1;
            }
            if (answer.missingReference()) {
                return 3;
            }
            if (answer.returned()) {
                return RETURNED;
            }
            return answer.status() == 422 ? 6 : 5;
        }

        // R-APL-43: stores the lists and retires the groups under the guard's locks of the realm's entities; null if the locks were not taken
        private DispatchStore.Settled retireListed(String realmId, List<ApplyAnswer.Listing> listed, List<String> groups, long now) {
            List<Parsed> parts = partsOf(realmId);
            DispatchStore.Settled[] retired = {DispatchStore.Settled.NONE};
            boolean locked = guarded.run(realmId, users(parts), sessions(parts), now + budget.lockMillis(), snapshots -> retired[0] = transactions.call(em -> {
                DispatchStore.storeListings(em, settings.source(), epoch, realmId, listed);
                return DispatchStore.retired(em, claim.attemptId(), groups, now);
            }));
            return locked ? retired[0] : null;
        }

        // R-SPI-122: settles the returned groups under the guard's locks of the realm's entities; false if the locks were not taken
        private boolean settleReturned(String realmId, List<CrossingChange> crossing, List<String> groups, long now) {
            List<Parsed> parts = partsOf(realmId);
            boolean locked = guarded.run(realmId, users(parts), sessions(parts), now + budget.lockMillis(), snapshots -> transactions.call(em -> {
                DispatchStore.Returned result = DispatchStore.returned(em, settings.source(), epoch, realmId, claim.attemptId(), crossing, groups, now,
                        settings.refreshMillis(), GroupDispatch::backoff);
                LOG.debugf("The other cluster returned attempt %s for groups %s: %s", claim.attemptId(), groups, result);
                return result;
            }));
            return locked;
        }

        private List<Parsed> partsOf(String realmId) {
            return parsed.stream().filter(part -> realmId.equals(part.member().realmId())).toList();
        }

        private Result result(Kind kind, String reason) {
            return new Result(kind, null, claim.attemptId(), claim.groupIds(), reason);
        }

        // users first, which the terminal items of a user need, then the terminal items, then the sessions (R-SPI-73, R-SPI-78, R-SPI-79)
        private SwitchyardBatch batch(Snapshots snapshots, List<Parsed> parts) {
            String realmName = snapshots.realmName();
            List<SwitchyardItem> items = new ArrayList<>();
            List<SwitchyardPayload> payloads = new ArrayList<>();
            Map<String, SwitchyardPayload> users = new HashMap<>();
            Set<String> deleted = new HashSet<>();
            Set<String> loggedOut = new HashSet<>();
            for (Parsed part : parts) {
                if (part.part() == Part.USER) {
                    SwitchyardPayload user = users.computeIfAbsent(part.snapshot().userId(), snapshots::user);
                    if (user instanceof UserDelete) {
                        deleted.add(user.userId());
                    }
                    add(items, payloads, part, user, realmName);
                } else if (part.part() == Part.SEALED) {
                    switch (part.payload()) {
                        case UserDelete delete -> deleted.add(delete.userId());
                        case SessionLogout logout -> loggedOut.add(Resync.key(logout.sessionId(), Boolean.TRUE.equals(logout.offline())));
                        default -> {
                        }
                    }
                }
            }
            for (Parsed part : parts) {
                // T-408: a session goes with the current state of its user while a group of that user is outstanding elsewhere, such as an unsent
                // reservation, so the destination never sees the session before its user; the item has an obligation of its own
                if (part.part() != Part.SESSION || users.containsKey(part.snapshot().userId())
                        || !dependencies.contains(OwnerKeys.user(part.snapshot().userId()))) {
                    continue;
                }
                SwitchyardPayload user = snapshots.user(part.snapshot().userId());
                users.put(part.snapshot().userId(), user);
                if (user instanceof UserDelete) {
                    deleted.add(user.userId());
                } else if (user != null) {
                    items.add(cipher.seal(SwitchyardBatch.SCHEMA_VERSION, realmName, settings.sourceVersion(), epoch, UUID.randomUUID().toString(),
                            UUID.fromString(part.member().groupId()), user));
                    payloads.add(user);
                }
            }
            for (Parsed part : parts) {
                if (part.part() != Part.SEALED || deleted.contains(part.payload().userId()) && BatchItems.needsUser(part.payload())) {
                    continue;
                }
                WriterCapture.SealedHeader header = part.header();
                boolean current = header.schemaVersion() == SwitchyardBatch.SCHEMA_VERSION && Objects.equals(header.realm(), realmName)
                        && Objects.equals(header.sourceVersion(), settings.sourceVersion()) && Objects.equals(header.keyId(), cipher.keyId());
                // the item goes as it was sealed; one sealed under an older header is sealed again with its IDs, as the batch's header binds it
                items.add(current ? part.item() : seal(part, part.payload(), realmName));
                payloads.add(part.payload());
            }
            for (Parsed part : parts) {
                if (part.part() != Part.SESSION) {
                    continue;
                }
                OutboxEntries.Snapshot snapshot = part.snapshot();
                boolean offline = Boolean.TRUE.equals(snapshot.offline());
                if (loggedOut.contains(Resync.key(snapshot.sessionId(), offline))) {
                    continue;
                }
                add(items, payloads, part, snapshots.session(snapshot.sessionId(), snapshot.userId(), offline), realmName);
            }
            return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), settings.source(), settings.sourceVersion(), cipher.keyId(),
                    realmName, clock.getAsLong(), BatchItems.userIds(payloads), BatchItems.sessionIds(payloads),
                    BatchItems.singleUseKeys(payloads), items, null, epoch, UUID.fromString(claim.attemptId()));
        }

        private void add(List<SwitchyardItem> items, List<SwitchyardPayload> payloads, Parsed part, SwitchyardPayload payload, String realmName) {
            items.add(seal(part, payload, realmName));
            payloads.add(payload);
        }

        private SwitchyardItem seal(Parsed part, SwitchyardPayload payload, String realmName) {
            return cipher.seal(SwitchyardBatch.SCHEMA_VERSION, realmName, settings.sourceVersion(), epoch, part.member().obligationId(),
                    UUID.fromString(part.member().groupId()), payload);
        }

        private Parsed parse(DispatchStore.Member member) throws ItemCipher.AuthenticationException, ItemCipher.UnknownTypeException {
            String kind = member.kind();
            if (UserUpsert.TYPE.equals(kind) || FederatedUserUpsert.TYPE.equals(kind) || SessionSync.TYPE.equals(kind)) {
                OutboxEntries.Snapshot snapshot = OutboxEntries.snapshot(member.sealedItem());
                boolean session = SessionSync.TYPE.equals(kind);
                if (snapshot.userId() == null || session == (snapshot.sessionId() == null)) {
                    throw new IllegalArgumentException("the snapshot does not name its " + (session ? "session" : "user"));
                }
                return new Parsed(member, session ? Part.SESSION : Part.USER, snapshot, null, null, null);
            }
            SwitchyardItem item = read(member.sealedItem(), SwitchyardItem.class);
            WriterCapture.SealedHeader header = read(member.sealedHeader(), WriterCapture.SealedHeader.class);
            if (!member.obligationId().equals(item.obligationId()) || item.groupId() == null || !member.groupId().equals(item.groupId().toString())) {
                throw new IllegalArgumentException("the item is bound to another obligation or group");
            }
            SwitchyardPayload payload = cipher.open(header.schemaVersion(), header.keyId(), header.realm(), header.sourceVersion(), epoch, item);
            return new Parsed(member, Part.SEALED, null, item, header, payload);
        }

        // R-TRC-9: the traces of the requests that wrote the parts, in recording order
        private static List<String> traceparents(List<Parsed> parts) {
            return parts.stream()
                    .map(part -> part.snapshot() != null ? part.snapshot().traceparent() : part.header() != null ? part.header().traceparent() : null)
                    .filter(Objects::nonNull)
                    .distinct()
                    .toList();
        }

        private static Set<String> users(List<Parsed> parts) {
            Set<String> users = new LinkedHashSet<>();
            for (Parsed part : parts) {
                String userId = part.snapshot() != null ? part.snapshot().userId() : part.payload().userId();
                if (userId != null) {
                    users.add(userId);
                }
            }
            return users;
        }

        private static Set<String> sessions(List<Parsed> parts) {
            Set<String> sessions = new LinkedHashSet<>();
            for (Parsed part : parts) {
                if (part.part() == Part.SESSION) {
                    sessions.add(part.snapshot().sessionId());
                } else if (part.payload() instanceof SessionLogout logout) {
                    sessions.add(logout.sessionId());
                }
            }
            return sessions;
        }
    }

    /** The short reason code that the dispatch row keeps; the log line has the details. */
    private static boolean delivered(Answer answer) {
        return answer.acknowledged() && answer.outcome() != DeliveryOutcome.FAILED;
    }

    private static boolean uncertain(Answer answer) {
        return answer.sent() && answer.status() < 0;
    }

    private static String reason(Answer answer) {
        return answer.reason() == null ? "the destination responded " + answer.status() : answer.reason();
    }

    static String code(Answer answer) {
        if (answer.missingReference()) {
            return missingCode(answer.missing());
        }
        if (!answer.sent()) {
            return NOT_SENT;
        }
        if (answer.status() < 0) {
            return NO_ANSWER;
        }
        return answer.outcome() == DeliveryOutcome.FAILED ? PROXY_FAILED : "rejected " + answer.status();
    }

    /** The reason that a group refused for a missing reference keeps, with the kind and name of the object (R-SPI-127). */
    public static String missingCode(MissingReference missing) {
        return MissingReference.Refusal.ERROR + " " + missing.kind().code() + " " + missing.name();
    }

    /** The wait before a retry, doubling with the time the group has been failing, from 100 ms up to a minute. */
    public static long backoff(long failingMillis) {
        return Math.min(MAX_BACKOFF_MILLIS, Math.max(FIRST_BACKOFF_MILLIS, failingMillis));
    }

    private static <T> T read(String json, Class<T> type) {
        if (json == null) {
            throw new IllegalArgumentException("no " + type.getSimpleName());
        }
        try {
            return MAPPER.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("not a " + type.getSimpleName() + ": " + e.getOriginalMessage(), e);
        }
    }
}
