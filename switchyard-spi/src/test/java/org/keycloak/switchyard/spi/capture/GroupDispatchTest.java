// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.crypto.spec.SecretKeySpec;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserLogout;
import org.keycloak.switchyard.common.UserUpsert;
import org.keycloak.switchyard.spi.ItemCipher;
import org.keycloak.switchyard.spi.outbox.OutboxEntries;
import org.keycloak.switchyard.spi.outbox.OwnerKeys;
import org.keycloak.switchyard.spi.store.DispatchStore;
import org.keycloak.switchyard.spi.store.SwitchyardJpaEntityProviderFactory;
import org.switchyardforkeycloak.spi.store.DispatchState;
import org.switchyardforkeycloak.spi.store.SwitchyardDispatchEntity;

/** One attempt of the common dispatch path on the changelog's schema in H2, with a fake clock, guard and destination, and crash barriers. */
class GroupDispatchTest {

    private static final ClusterName SOURCE = ClusterName.BLUE;
    private static final String EPOCH = UUID.randomUUID().toString();
    private static final String REALM_ID = "realm-id";
    private static final String REALM = "test";
    // sorts before REALM_ID, so the attempt sends its batch first
    private static final String OTHER_REALM_ID = "other-realm-id";
    private static final String VERSION = "26.8.3";
    private static final long NOW = 10_000_000;
    private static final long WINDOW = 5_000;
    private static final long SKEW = 5_000;
    private static final long MAX_RETRY = Duration.ofHours(1).toMillis();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final GroupDispatch.Settings SETTINGS = new GroupDispatch.Settings(SOURCE, VERSION, WINDOW, SKEW, 16, MAX_RETRY,
            GroupDispatch.Budget.live(Duration.ofMillis(300)), GroupDispatch.Budget.relay(Duration.ofSeconds(5)));

    private final ItemCipher cipher = new ItemCipher(new SecretKeySpec(new byte[32], "AES"));
    private final AtomicLong clock = new AtomicLong(NOW);
    private final AtomicReference<CaptureRecord> view = new AtomicReference<>(recording(CaptureRoute.DIRECT));
    private final AtomicReference<String> queue = new AtomicReference<>();
    private final AtomicLong readySince = new AtomicLong(0);
    private final Map<String, SwitchyardPayload> users = new HashMap<>();
    private final Set<String> sessions = new HashSet<>();
    private final List<Sent> sent = new ArrayList<>();
    private final List<Long> lockDeadlines = new ArrayList<>();
    private Function<SwitchyardBatch, GroupDispatch.Answer> destination = batch -> new GroupDispatch.Answer(200, DeliveryOutcome.APPLIED, null,
            null, true);
    private long lockWait;
    private boolean lockTaken = true;
    private boolean realmGone;
    private Runnable underGuard = () -> {
    };
    private GroupDispatch.Point crashAt;

    private Connection keepAlive;
    private SessionFactory factory;
    private GroupDispatch dispatch;

    private record Sent(CaptureRoute route, SwitchyardBatch batch, long deadline, long timeout, long at) {
    }

    @BeforeEach
    void open() throws Exception {
        String url = "jdbc:h2:mem:group-dispatch-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        keepAlive = DriverManager.getConnection(url);
        var database = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(keepAlive));
        database.setDatabaseChangeLogTableName("DATABASECHANGELOG_SWITCHYARD");
        database.setDatabaseChangeLogLockTableName("DATABASECHANGELOGLOCK_SWITCHYARD");
        new Liquibase(SwitchyardJpaEntityProviderFactory.CHANGELOG, new ClassLoaderResourceAccessor(), database).update("");
        Configuration configuration = new Configuration().setProperty("hibernate.connection.url", url);
        SwitchyardJpaEntityProviderFactory.ENTITIES.forEach(configuration::addAnnotatedClass);
        factory = configuration.buildSessionFactory();
        dispatch = new GroupDispatch(SETTINGS, cipher, view::get, queue::get, route -> readySince.get(), this::inTransaction, this::guard,
                this::send, clock::get, point -> {
                    if (point == crashAt) {
                        throw new Crash(point);
                    }
                });
        users.put("u1", OutboxRelayTest.upsert("u1", "alice"));
        sessions.add("s1");
    }

    @AfterEach
    void close() throws Exception {
        factory.close();
        keepAlive.close();
    }

    @Test
    void aLiveDirectSendCarriesItsApplyByFromTheMarkAndRetiresOnSuccess() {
        String group = record(NOW, user("u1"), sealed(new UserLogout("u1")), session("s1", "u1"));
        lockWait = 120;
        List<String> obligations = obligations(group);

        GroupDispatch.Result result = dispatch.attempt(group, GroupDispatch.Origin.LIVE);

        assertEquals(GroupDispatch.Kind.DELIVERED, result.kind());
        Sent only = sent.getFirst();
        assertEquals(CaptureRoute.DIRECT, only.route());
        assertEquals(NOW + 120 + WINDOW, only.deadline(), "R-SPI-89: from the send, not from the capture");
        assertEquals(300, only.timeout(), "the live send has its own budget after the lock");
        assertEquals(List.of(NOW + 300), lockDeadlines);
        SwitchyardBatch batch = only.batch();
        assertEquals(EPOCH, batch.recordingEpoch());
        assertEquals(result.attemptId(), batch.attemptId().toString());
        assertEquals(List.of(UserUpsert.TYPE, UserLogout.TYPE, SessionSync.TYPE), batch.items().stream().map(SwitchyardItem::type).toList());
        assertEquals(obligations, batch.items().stream().map(SwitchyardItem::obligationId).toList(), "one item per obligation");
        assertTrue(batch.items().stream().allMatch(item -> group.equals(item.groupId().toString())));
        assertEquals(0L, rows());
    }

    @Test
    void theRelaySharesOneBudgetForTheLockAndTheSend() {
        String group = record(NOW, user("u1"));
        lockWait = 2_000;

        assertEquals(GroupDispatch.Kind.DELIVERED, dispatch.attempt(group, GroupDispatch.Origin.RELAY).kind());

        assertEquals(List.of(NOW + 5_000), lockDeadlines);
        assertEquals(3_000, sent.getFirst().timeout(), "what the lock left of the relay's 5 s");
        assertEquals(NOW + 2_000 + WINDOW, sent.getFirst().deadline());
    }

    @Test
    void aMissingLiveProxyOutcomeIsRecoveredAtItsNonDefaultGraceAndNotBefore() {
        view.set(recording(CaptureRoute.PROXY));
        long grace = 2_000;
        String group = record(NOW + grace, user("u1"));

        clock.set(NOW + grace - 1);
        GroupDispatch.Result early = dispatch.attempt(group, GroupDispatch.Origin.RELAY);
        assertEquals(GroupDispatch.Kind.REFUSED, early.kind());
        assertEquals(DispatchStore.Refusal.NOT_DUE, early.refusal());
        assertTrue(sent.isEmpty());

        clock.set(NOW + grace);
        assertEquals(GroupDispatch.Kind.DELIVERED, dispatch.attempt(group, GroupDispatch.Origin.RELAY).kind());
        assertEquals(NOW + grace + WINDOW, sent.getFirst().deadline(), "R-SPI-111: the relay's Accept-By is its send time plus the window");
    }

    @Test
    void aCrashAfterTheSendKeepsTheFenceOfTheActualDeadlineAcrossARestart() {
        String group = record(NOW, user("u1"));
        lockWait = 100;
        crashAt = GroupDispatch.Point.ANSWERED;
        destination = batch -> GroupDispatch.Answer.none("no answer");

        assertThrows(Crash.class, () -> dispatch.attempt(group, GroupDispatch.Origin.LIVE));

        long fence = NOW + 100 + WINDOW + SKEW;
        SwitchyardDispatchEntity row = row(group);
        assertEquals(DispatchState.IN_FLIGHT, row.getState());
        assertEquals(fence, row.getRetryFence());
        crashAt = null;
        lockWait = 0;
        clock.set(fence);
        assertEquals(DispatchStore.Refusal.NOT_DUE, dispatch.attempt(group, GroupDispatch.Origin.RELAY).refusal(), "not before the fence");
        clock.set(fence + 1);
        destination = batch -> new GroupDispatch.Answer(200, DeliveryOutcome.APPLIED, null, null, true);
        assertEquals(GroupDispatch.Kind.DELIVERED, dispatch.attempt(group, GroupDispatch.Origin.RELAY).kind());
        assertEquals(0L, rows());
    }

    @Test
    void aCrashBeforeTheMarkLeavesOnlyTheReservationFenceThatCoversAnyDeadline() {
        String group = record(NOW, user("u1"));
        crashAt = GroupDispatch.Point.RESERVED;

        assertThrows(Crash.class, () -> dispatch.attempt(group, GroupDispatch.Origin.LIVE));

        SwitchyardDispatchEntity row = row(group);
        assertEquals(DispatchState.RESERVED, row.getState());
        assertEquals(NOW + 300 + WINDOW + SKEW, row.getRetryFence(), "the latest mark the lock budget allows, plus the window and the skew");
        assertTrue(sent.isEmpty());
    }

    @Test
    void anUnansweredSendWaitsForItsFenceWhileARejectionRetriesAfterTheBackoff() {
        String unanswered = record(NOW, user("u1"));
        destination = batch -> GroupDispatch.Answer.none("timeout");
        assertEquals(GroupDispatch.Kind.FAILED, dispatch.attempt(unanswered, GroupDispatch.Origin.LIVE).kind());
        SwitchyardDispatchEntity row = row(unanswered);
        assertEquals(DispatchState.PENDING, row.getState());
        assertEquals(NOW, row.getFailedSince(), "R-SPI-109: failed, not like a new entry");
        assertEquals(NOW + WINDOW + SKEW, row.getDueAt(), "R-SPI-90: the destination may apply it until its Apply-By");

        users.put("u2", OutboxRelayTest.upsert("u2", "bob"));
        String rejected = record(NOW, user("u2"));
        destination = batch -> new GroupDispatch.Answer(503, null, null, "unavailable", true);
        assertEquals(GroupDispatch.Kind.FAILED, dispatch.attempt(rejected, GroupDispatch.Origin.LIVE).kind());
        assertEquals(NOW + GroupDispatch.FIRST_BACKOFF_MILLIS, row(rejected).getDueAt());
        assertEquals("rejected 503", row(rejected).getReason());

        clock.set(NOW + 1_000);
        assertEquals(GroupDispatch.Kind.FAILED, dispatch.attempt(rejected, GroupDispatch.Origin.RELAY).kind());
        assertEquals(NOW, row(rejected).getFailedSince(), "a retry keeps the first failure");
        assertEquals(NOW + 2_000, row(rejected).getDueAt(), "the backoff grows with the time it has been failing");
    }

    @Test
    void anUnansweredAttemptHoldsBackLaterWorkOnItsOwnersUntilItsFenceWhichARejectedOneDoesNot() {
        String unanswered = record(NOW, user("u1"));
        destination = batch -> GroupDispatch.Answer.none("timeout");
        assertEquals(GroupDispatch.Kind.FAILED, dispatch.attempt(unanswered, GroupDispatch.Origin.LIVE).kind());
        destination = batch -> new GroupDispatch.Answer(200, null, null, null, true);

        String later = record(NOW + 2_000, session("s1", "u1"));
        GroupDispatch.Result held = dispatch.attempt(later, GroupDispatch.Origin.LIVE);
        assertEquals(DispatchStore.Refusal.BLOCKED, held.refusal(), "R-SPI-90: the destination may still apply the earlier send");
        clock.set(NOW + WINDOW + SKEW + 1);
        assertEquals(GroupDispatch.Kind.DELIVERED, dispatch.attempt(later, GroupDispatch.Origin.RELAY).kind());
        assertEquals(0, rows(), "the retry carries both groups");

        String rejected = record(clock.get(), user("u1"));
        destination = batch -> new GroupDispatch.Answer(503, null, null, "unavailable", true);
        assertEquals(GroupDispatch.Kind.FAILED, dispatch.attempt(rejected, GroupDispatch.Origin.LIVE).kind());
        assertNull(row(rejected).getRetryFence(), "nothing of a rejected send can apply later");
        destination = batch -> new GroupDispatch.Answer(200, null, null, null, true);
        List<SwitchyardBatch> sent = new ArrayList<>();
        destination = batch -> {
            sent.add(batch);
            return new GroupDispatch.Answer(200, null, null, null, true);
        };
        String next = record(clock.get() + 2_000, session("s1", "u1"));
        assertEquals(GroupDispatch.Kind.DELIVERED, dispatch.attempt(next, GroupDispatch.Origin.LIVE).kind(), "nothing of the rejected send can apply later");
        assertEquals(List.of(UserUpsert.TYPE, SessionSync.TYPE), sent.getFirst().items().stream().map(SwitchyardItem::type).toList(),
                "the session carries the user that the failed group holds");
        clock.addAndGet(GroupDispatch.FIRST_BACKOFF_MILLIS);
        assertEquals(GroupDispatch.Kind.DELIVERED, dispatch.attempt(rejected, GroupDispatch.Origin.RELAY).kind());
        assertEquals(0, rows());
    }

    @Test
    void aSessionGoesWithItsUserWhileTheUsersGroupIsOutstandingElsewhere() throws Exception {
        String user = record(NOW + 2_000, user("u1"));
        crashAt = GroupDispatch.Point.RESERVED;
        assertThrows(Crash.class, () -> dispatch.attempt(user, GroupDispatch.Origin.LIVE));
        crashAt = null;
        String session = record(NOW + 2_000, session("s1", "u1"));
        List<String> sessionObligations = obligations(session);

        assertEquals(GroupDispatch.Kind.DELIVERED, dispatch.attempt(session, GroupDispatch.Origin.LIVE).kind());
        SwitchyardBatch batch = sent.getFirst().batch();
        assertEquals(2, batch.items().size());
        assertEquals(users.get("u1"), cipher.open(batch, batch.items().getFirst()), "T-408: the unsent reservation's user goes first");
        assertFalse(obligations(user).contains(batch.items().getFirst().obligationId()), "an obligation of its own");
        assertEquals(sessionObligations, List.of(batch.items().get(1).obligationId()));

        clock.set(row(user).getRetryFence() + 1);
        assertEquals(GroupDispatch.Kind.DELIVERED, dispatch.attempt(user, GroupDispatch.Origin.RELAY).kind());
        String later = record(clock.get() + 2_000, session("s1", "u1"));
        assertEquals(GroupDispatch.Kind.DELIVERED, dispatch.attempt(later, GroupDispatch.Origin.LIVE).kind());
        assertEquals(1, sent.getLast().batch().items().size(), "without outstanding work of the user, the session goes alone");
    }

    @Test
    void aSendThatNeverLeftRetriesAfterTheBackoffWithoutAFence() {
        String group = record(NOW, user("u1"));
        destination = batch -> GroupDispatch.Answer.unsent("no peer-url");

        assertEquals(GroupDispatch.Kind.FAILED, dispatch.attempt(group, GroupDispatch.Origin.LIVE).kind());
        assertEquals(NOW + GroupDispatch.FIRST_BACKOFF_MILLIS, row(group).getDueAt());
    }

    @Test
    void aCheckThatFailsBeforeAnyIoCancelsWithoutANewFence() {
        String group = record(NOW + 2_000, user("u1"));

        lockWait = 301;
        GroupDispatch.Result late = dispatch.attempt(group, GroupDispatch.Origin.LIVE);
        assertEquals(GroupDispatch.Kind.CANCELLED, late.kind());
        assertPendingWithoutAttempt(group, NOW + 2_000);

        lockWait = 0;
        underGuard = () -> view.set(recording(CaptureRoute.PROXY));
        assertEquals(GroupDispatch.Kind.CANCELLED, dispatch.attempt(group, GroupDispatch.Origin.LIVE).kind(), "the route changed");
        view.set(recording(CaptureRoute.DIRECT));
        underGuard = () -> {
        };

        lockTaken = false;
        assertEquals(GroupDispatch.Kind.CANCELLED, dispatch.attempt(group, GroupDispatch.Origin.LIVE).kind(), "the lock was not taken");
        assertPendingWithoutAttempt(group, NOW + 2_000);
        assertTrue(sent.isEmpty());
    }

    @Test
    void aCancellationKeepsThePriorAttemptsFenceSoItsLateConfirmationStillRetires() {
        String group = record(NOW, user("u1"));
        crashAt = GroupDispatch.Point.MARKED;
        assertThrows(Crash.class, () -> dispatch.attempt(group, GroupDispatch.Origin.LIVE));
        String first = row(group).getAttemptId();
        long fence = row(group).getRetryFence();

        crashAt = null;
        clock.set(fence + 1);
        lockTaken = false;
        assertEquals(GroupDispatch.Kind.CANCELLED, dispatch.attempt(group, GroupDispatch.Origin.RELAY).kind());
        assertEquals(first, row(group).getAttemptId());
        assertEquals(fence, row(group).getRetryFence());

        assertEquals(Integer.valueOf(1), inTransaction(em -> DispatchStore.retired(em, first, List.of(group))));
    }

    @Test
    void anAttemptMarkedOnASharedOwnerAfterTheClaimDefersTheNextOneUnderTheGuard() {
        String first = record(NOW + 2_000, user("u1"));
        String second = record(NOW, session("s1", "u1"));
        underGuard = () -> {
            underGuard = () -> {
            };
            crashAt = GroupDispatch.Point.MARKED;
            assertThrows(Crash.class, () -> dispatch.attempt(first, GroupDispatch.Origin.LIVE));
            crashAt = null;
        };

        GroupDispatch.Result deferred = dispatch.attempt(second, GroupDispatch.Origin.LIVE);

        assertEquals(GroupDispatch.Kind.CANCELLED, deferred.kind());
        assertTrue(deferred.reason().endsWith(DispatchStore.Refusal.BLOCKED.name()), deferred.reason());
        assertEquals(DispatchState.IN_FLIGHT, row(first).getState());
        assertPendingWithoutAttempt(second, NOW);
        assertTrue(sent.isEmpty());
    }

    @Test
    void readyTimeExhaustionDeadLettersOnlyTheGroupsThatFailedForTheWholeBudget() {
        String old = record(NOW, user("u1"));
        clock.set(NOW + MAX_RETRY / 2);
        String recent = record(NOW + MAX_RETRY / 2, session("s1", "u1"));
        destination = batch -> new GroupDispatch.Answer(503, null, null, "unavailable", true);

        readySince.set(NOW + MAX_RETRY / 4);
        clock.set(NOW + MAX_RETRY);
        assertEquals(GroupDispatch.Kind.FAILED, dispatch.attempt(old, GroupDispatch.Origin.RELAY).kind());
        assertEquals(DispatchState.PENDING, row(old).getState(), "the time before the destination was ready is not charged");

        readySince.set(0);
        clock.set(row(old).getDueAt());
        GroupDispatch.Result result = dispatch.attempt(old, GroupDispatch.Origin.RELAY);
        assertEquals(GroupDispatch.Kind.FAILED, result.kind());
        assertEquals(List.of(old, recent).stream().sorted().toList(), result.groupIds());
        assertEquals(DispatchState.DEAD_LETTER, row(old).getState());
        assertEquals(DispatchState.PENDING, row(recent).getState());
    }

    @Test
    void aQueuedAcceptanceWaitsForItsConfirmationAndAPermanentRejectionDeadLetters() {
        view.set(recording(CaptureRoute.PROXY));
        queue.set("queue-1");
        String group = record(NOW, user("u1"));
        destination = batch -> new GroupDispatch.Answer(202, DeliveryOutcome.QUEUED, "queue-1", null, true);

        GroupDispatch.Result queued = dispatch.attempt(group, GroupDispatch.Origin.LIVE);

        assertEquals(GroupDispatch.Kind.QUEUED, queued.kind());
        assertEquals(DispatchState.QUEUED, row(group).getState());
        assertNull(row(group).getDueAt());
        assertEquals(Integer.valueOf(1), inTransaction(em -> DispatchStore.retired(em, queued.attemptId(), List.of(group))), "the delayed confirmation");

        String rejected = record(NOW, user("u1"));
        destination = batch -> new GroupDispatch.Answer(422, null, null, "unprocessable", true);
        assertEquals(GroupDispatch.Kind.DEAD_LETTERED, dispatch.attempt(rejected, GroupDispatch.Origin.LIVE).kind());
        assertEquals(DispatchState.DEAD_LETTER, row(rejected).getState());
    }

    /** D-376: each realm's batch settles its own groups, so an applied realm retires at once and one the attempt never reached retries. */
    @Test
    void eachRealmsBatchSettlesTheGroupsOfThatRealm() {
        view.set(recording(CaptureRoute.PROXY));
        queue.set("queue-1");
        String here = record(NOW, user("u1"));
        String there = record(NOW, user("u1", OTHER_REALM_ID));
        destination = batch -> REALM.equals(batch.realm()) ? new GroupDispatch.Answer(200, DeliveryOutcome.APPLIED, null, null, true)
                : new GroupDispatch.Answer(202, DeliveryOutcome.QUEUED, "queue-1", null, true);

        GroupDispatch.Result queued = dispatch.attempt(here, GroupDispatch.Origin.LIVE);

        assertEquals(GroupDispatch.Kind.QUEUED, queued.kind());
        assertEquals(Set.of(here, there), Set.copyOf(queued.groupIds()), "one attempt, a batch per realm");
        assertNull(row(here), "the applied realm's group retires without waiting for the other realm's callback");
        assertEquals(DispatchState.QUEUED, row(there).getState());

        users.put("u2", OutboxRelayTest.upsert("u2", "bob"));
        String notReached = record(NOW, user("u2"));
        String rejected = record(NOW, user("u2", OTHER_REALM_ID));
        destination = batch -> new GroupDispatch.Answer(503, null, null, null, true);

        assertEquals(GroupDispatch.Kind.FAILED, dispatch.attempt(notReached, GroupDispatch.Origin.LIVE).kind());
        assertEquals("rejected 503", row(rejected).getReason());
        assertEquals(DispatchState.PENDING, row(notReached).getState(), "the realm after the failed one was never sent");
        assertEquals(GroupDispatch.NOT_SENT, row(notReached).getReason());
    }

    @Test
    void anUnreadableGroupDeadLettersAloneAndARemovedRealmRetires() {
        String broken = UUID.randomUUID().toString();
        inTransaction(em -> {
            DispatchStore.record(em, SOURCE, EPOCH, broken, List.of(new DispatchStore.NewObligation(UUID.randomUUID().toString(), REALM_ID,
                    UserLogout.TYPE, OwnerKeys.user("u1"), null, "{not json", "{}")), NOW, NOW);
            return null;
        });
        String good = record(NOW, user("u1"));

        GroupDispatch.Result result = dispatch.attempt(good, GroupDispatch.Origin.RELAY);

        assertEquals(GroupDispatch.Kind.DELIVERED, result.kind());
        assertEquals(List.of(good), result.groupIds());
        assertEquals(DispatchState.DEAD_LETTER, row(broken).getState());

        String gone = record(NOW, user("u1"));
        realmGone = true;
        assertEquals(GroupDispatch.Kind.DELIVERED, dispatch.attempt(gone, GroupDispatch.Origin.RELAY).kind());
        assertNull(row(gone));
    }

    @Test
    void aRemovedUserTakesItsItemsAlongAndALogoutReplacesTheSessionSnapshot() {
        users.remove("u1");
        sessions.remove("s1");
        String group = record(NOW, user("u1"), sealed(new UserLogout("u1")), sealed(new SessionLogout("s2", "u1", null)), session("s2", "u1"),
                session("s1", "u1"), sealed(new SingleUsePut("code-1", NOW + 60_000, Map.of())));

        assertEquals(GroupDispatch.Kind.DELIVERED, dispatch.attempt(group, GroupDispatch.Origin.LIVE).kind());

        SwitchyardBatch batch = sent.getFirst().batch();
        assertEquals(List.of(UserDelete.TYPE, SessionLogout.TYPE, SingleUsePut.TYPE, SessionLogout.TYPE),
                batch.items().stream().map(SwitchyardItem::type).toList());
        assertEquals(1, batch.singleUseKeys().size());
    }

    @Test
    void aSealedItemOfAnOlderVersionIsSealedAgainWithItsIds() throws Exception {
        String group = UUID.randomUUID().toString();
        String obligation = UUID.randomUUID().toString();
        SwitchyardItem old = cipher.seal(SwitchyardBatch.SCHEMA_VERSION, REALM, "26.6.4", EPOCH, obligation, UUID.fromString(group),
                new UserLogout("u1"));
        inTransaction(em -> {
            DispatchStore.record(em, SOURCE, EPOCH, group, List.of(new DispatchStore.NewObligation(obligation, REALM_ID, UserLogout.TYPE,
                    OwnerKeys.user("u1"), null, json(old), json(new WriterCapture.SealedHeader(SwitchyardBatch.SCHEMA_VERSION, REALM, "26.6.4",
                            cipher.keyId(), NOW)))), NOW, NOW);
            return null;
        });

        assertEquals(GroupDispatch.Kind.DELIVERED, dispatch.attempt(group, GroupDispatch.Origin.RELAY).kind());

        SwitchyardBatch batch = sent.getFirst().batch();
        assertEquals(new UserLogout("u1"), cipher.open(batch, batch.items().getFirst()));
        assertEquals(obligation, batch.items().getFirst().obligationId());
    }

    private void assertPendingWithoutAttempt(String group, long dueAt) {
        SwitchyardDispatchEntity row = row(group);
        assertEquals(DispatchState.PENDING, row.getState());
        assertNull(row.getAttemptId());
        assertNull(row.getRetryFence());
        assertTrue(row.getDueAt() >= dueAt);
    }

    private boolean guard(String realmId, Set<String> lockUsers, Set<String> lockSessions, long deadline, Consumer<GroupDispatch.Snapshots> work) {
        lockDeadlines.add(deadline);
        if (!lockTaken) {
            clock.set(deadline + 1);
            return false;
        }
        clock.addAndGet(lockWait);
        if (realmGone) {
            return true;
        }
        underGuard.run();
        work.accept(new GroupDispatch.Snapshots() {
            @Override
            public String realmName() {
                return REALM_ID.equals(realmId) ? REALM : realmId;
            }

            @Override
            public SwitchyardPayload user(String userId) {
                SwitchyardPayload user = users.get(userId);
                return user == null ? new UserDelete(userId) : user;
            }

            @Override
            public SwitchyardPayload session(String sessionId, String userId, boolean offline) {
                return sessions.contains(sessionId) ? OutboxRelayTest.sessionOf(sessionId, userId) : new SessionLogout(sessionId, userId, null);
            }
        });
        return true;
    }

    private GroupDispatch.Answer send(CaptureRoute route, SwitchyardBatch batch, long deadline, long timeout) {
        sent.add(new Sent(route, batch, deadline, timeout, clock.get()));
        return destination.apply(batch);
    }

    private interface Member {
        DispatchStore.NewObligation of(String group);
    }

    private String record(long dueAt, Member... members) {
        String group = UUID.randomUUID().toString();
        inTransaction(em -> {
            DispatchStore.record(em, SOURCE, EPOCH, group, java.util.Arrays.stream(members).map(member -> member.of(group)).toList(), clock.get(),
                    dueAt);
            return null;
        });
        return group;
    }

    private static Member user(String userId) {
        return user(userId, REALM_ID);
    }

    private static Member user(String userId, String realmId) {
        return group -> new DispatchStore.NewObligation(UUID.randomUUID().toString(), realmId, UserUpsert.TYPE, OwnerKeys.user(userId), null,
                json(new OutboxEntries.Snapshot(userId, null, null)), null);
    }

    private static Member session(String sessionId, String userId) {
        return group -> new DispatchStore.NewObligation(UUID.randomUUID().toString(), REALM_ID, SessionSync.TYPE, OwnerKeys.session(sessionId),
                OwnerKeys.user(userId), json(new OutboxEntries.Snapshot(userId, sessionId, false)), null);
    }

    private Member sealed(SwitchyardPayload payload) {
        return group -> {
            String obligation = UUID.randomUUID().toString();
            SwitchyardItem item = cipher.seal(SwitchyardBatch.SCHEMA_VERSION, REALM, VERSION, EPOCH, obligation, UUID.fromString(group), payload);
            OutboxEntries.Owner owner = OutboxEntries.owner(payload);
            return new DispatchStore.NewObligation(obligation, REALM_ID, item.type(), owner.key(), owner.container(), json(item),
                    json(new WriterCapture.SealedHeader(SwitchyardBatch.SCHEMA_VERSION, REALM, VERSION, cipher.keyId(), NOW)));
        };
    }

    private List<String> obligations(String group) {
        return inTransaction(em -> em.createQuery("SELECT b.obligationId FROM SwitchyardObligationEntity b WHERE b.groupId = :g"
                + " ORDER BY b.groupPosition", String.class).setParameter("g", group).getResultList());
    }

    private SwitchyardDispatchEntity row(String group) {
        return inTransaction(em -> em.find(SwitchyardDispatchEntity.class, group));
    }

    private long rows() {
        return inTransaction(em -> em.createQuery("SELECT COUNT(d) FROM SwitchyardDispatchEntity d", Long.class).getSingleResult());
    }

    private static CaptureRecord recording(CaptureRoute route) {
        return new CaptureRecord(CaptureState.RECORDING, NOW, route, 1L, ClusterName.GREEN, EPOCH, null);
    }

    private static String json(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private <T> T inTransaction(Function<EntityManager, T> work) {
        try (EntityManager em = factory.createEntityManager()) {
            em.getTransaction().begin();
            T result = work.apply(em);
            em.getTransaction().commit();
            return result;
        }
    }

    private static final class Crash extends RuntimeException {
        private Crash(GroupDispatch.Point point) {
            super("crash at " + point);
        }
    }
}
