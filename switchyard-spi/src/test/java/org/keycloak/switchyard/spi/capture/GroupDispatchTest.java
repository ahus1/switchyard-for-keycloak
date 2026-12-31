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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.crypto.spec.SecretKeySpec;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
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
import org.keycloak.switchyard.common.ApplyAnswer;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CrossingChange;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.MissingReference;
import org.keycloak.switchyard.common.NodeReply;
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
import org.keycloak.switchyard.spi.SwitchyardMetrics;
import org.keycloak.switchyard.spi.outbox.OutboxEntries;
import org.keycloak.switchyard.spi.outbox.OwnerKeys;
import org.keycloak.switchyard.spi.store.DispatchStore;
import org.keycloak.switchyard.spi.store.SwitchyardJpaEntityProviderFactory;
import org.switchyardforkeycloak.spi.store.DispatchState;
import org.switchyardforkeycloak.spi.store.SwitchyardDispatchEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardObligationEntity;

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
    private static final long REQUEST_TIMEOUT = 30_000;
    private static final long REFRESH = 60_000;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final GroupDispatch.Settings SETTINGS = new GroupDispatch.Settings(SOURCE, VERSION, WINDOW, SKEW, 16, MAX_RETRY, REFRESH,
            GroupDispatch.Budget.live(Duration.ofMillis(300)), GroupDispatch.Budget.relay(Duration.ofSeconds(5)));

    private final ItemCipher cipher = new ItemCipher(new SecretKeySpec(new byte[32], "AES"));
    private final AtomicLong clock = new AtomicLong(NOW);
    private final AtomicReference<CaptureRecord> view = new AtomicReference<>(recording(CaptureRoute.DIRECT));
    private final AtomicReference<String> queue = new AtomicReference<>();
    private final AtomicBoolean gateHeld = new AtomicBoolean();
    private final List<Boolean> gateHeldAtSend = new ArrayList<>();
    private final List<String> claimedUnderGate = new ArrayList<>();
    private final List<String> refreshed = new ArrayList<>();
    private final AtomicLong readySince = new AtomicLong(0);
    private final Map<String, SwitchyardPayload> users = new HashMap<>();
    private final Set<String> sessions = new HashSet<>();
    private final List<Sent> sent = new ArrayList<>();
    private final List<Long> lockDeadlines = new ArrayList<>();
    private final ObligationCounter counter = new ObligationCounter(UUID.randomUUID());
    private final MeterRegistry registry = new SimpleMeterRegistry();

    {
        counter.metrics(SwitchyardMetrics.of(registry));
    }
    private Function<SwitchyardBatch, GroupDispatch.Answer> destination = batch -> new GroupDispatch.Answer(200, DeliveryOutcome.APPLIED, null,
            null, true, null, null);
    private long lockWait;
    private boolean lockTaken = true;
    private boolean realmGone;
    private Runnable underGuard = () -> {
    };
    private GroupDispatch.Point crashAt;

    private Connection keepAlive;
    private SessionFactory factory;
    private GroupDispatch dispatch;

    private record Sent(CaptureRoute route, SwitchyardBatch batch, long deadline, long timeout, long at, String expectedQueue, List<String> traceparents) {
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
        GroupDispatch.QueueView queueView = new GroupDispatch.QueueView() {
            @Override
            public String current() {
                return queue.get();
            }

            @Override
            public void refresh(String named) {
                refreshed.add(named);
            }

            @Override
            public long lostFence(long now) {
                return now + REQUEST_TIMEOUT;
            }
        };
        dispatch = new GroupDispatch(SETTINGS, cipher, view::get, queueView, route -> readySince.get(), this::inTransaction, this::guard,
                this::send, clock::get, point -> {
                    if (point == crashAt) {
                        throw new Crash(point);
                    }
                }, () -> {
                    gateHeld.set(true);
                    return () -> {
                        claimedUnderGate.addAll(inTransaction(em -> em.createQuery("SELECT d.groupId FROM SwitchyardDispatchEntity d"
                                + " WHERE d.state = :reserved", String.class).setParameter("reserved", DispatchState.RESERVED).getResultList()));
                        gateHeld.set(false);
                    };
                }, counter);
        users.put("u1", upsert("u1", "alice"));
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
        assertEquals(3, counter.counts(EPOCH).confirmed(), "R-STA-45: each obligation of the applied group once");
        assertEquals(3, registry.get("switchyard.outbox.confirmed").counter().count(), "R-MET-27");
    }

    @Test
    void claimsUnderTheDirectGateAndSendsAfterReleasingIt() {
        String group = record(NOW, user("u1"));

        assertEquals(GroupDispatch.Kind.DELIVERED, dispatch.attempt(group, GroupDispatch.Origin.LIVE).kind());

        assertEquals(List.of(group), claimedUnderGate);
        assertEquals(List.of(false), gateHeldAtSend);
        assertFalse(gateHeld.get());
    }

    // R-TRC-9: the relay's span links to the traces of the requests that wrote the obligations it sends
    @Test
    void theSendNamesTheTracesThatWroteItsObligations() {
        String first = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";
        String second = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
        String group = record(NOW, session("s1", "u1", first), sealed(new UserLogout("u2"), second), session("s2", "u1", first));

        assertEquals(GroupDispatch.Kind.DELIVERED, dispatch.attempt(group, GroupDispatch.Origin.RELAY).kind());

        assertEquals(List.of(first, second), sent.getFirst().traceparents());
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
        queue.set("queue-1");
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
        destination = batch -> new GroupDispatch.Answer(200, DeliveryOutcome.APPLIED, null, null, true, null, null);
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

        users.put("u2", upsert("u2", "bob"));
        String rejected = record(NOW, user("u2"));
        destination = batch -> new GroupDispatch.Answer(503, null, null, "unavailable", true, null, null);
        assertEquals(GroupDispatch.Kind.FAILED, dispatch.attempt(rejected, GroupDispatch.Origin.LIVE).kind());
        assertEquals(NOW + GroupDispatch.FIRST_BACKOFF_MILLIS, row(rejected).getDueAt());
        assertEquals("rejected 503", row(rejected).getReason());

        clock.set(NOW + 1_000);
        assertEquals(GroupDispatch.Kind.FAILED, dispatch.attempt(rejected, GroupDispatch.Origin.RELAY).kind());
        assertEquals(NOW, row(rejected).getFailedSince(), "a retry keeps the first failure");
        assertEquals(NOW + 2_000, row(rejected).getDueAt(), "the backoff grows with the time it has been failing");
    }

    /** D-387: a group of only single-use records with an unknown outcome is never released, as no lock holds back its late delivery. */
    @Test
    void aSingleUseOnlyGroupWithAnUnknownOutcomeIsNeverReleased() {
        String singleUse = record(NOW, sealed(new SingleUsePut("code-1", NOW + 60_000, Map.of())));
        String mixed = record(NOW, user("u1"), sealed(new SingleUsePut("code-2", NOW + 60_000, Map.of())));
        String rejected = record(NOW, sealed(new SingleUsePut("code-3", NOW + 60_000, Map.of())));
        destination = batch -> GroupDispatch.Answer.none("a load balancer responded 502");

        assertEquals(GroupDispatch.Kind.FAILED, dispatch.attempt(singleUse, GroupDispatch.Origin.LIVE).kind());
        assertEquals(GroupDispatch.Kind.FAILED, dispatch.attempt(mixed, GroupDispatch.Origin.LIVE).kind());
        destination = batch -> new GroupDispatch.Answer(503, null, null, "unavailable", true, null, null);
        assertEquals(GroupDispatch.Kind.FAILED, dispatch.attempt(rejected, GroupDispatch.Origin.LIVE).kind());

        assertTrue(row(singleUse).isNoRelease());
        assertFalse(row(mixed).isNoRelease(), "Guard holds back the user's later changes");
        assertFalse(row(rejected).isNoRelease(), "a certain refusal cannot apply later");
    }

    @Test
    void anUnansweredAttemptHoldsBackLaterWorkOnItsOwnersUntilItsFenceWhichARejectedOneDoesNot() {
        String unanswered = record(NOW, user("u1"));
        destination = batch -> GroupDispatch.Answer.none("timeout");
        assertEquals(GroupDispatch.Kind.FAILED, dispatch.attempt(unanswered, GroupDispatch.Origin.LIVE).kind());
        destination = batch -> new GroupDispatch.Answer(200, null, null, null, true, null, null);

        String later = record(NOW + 2_000, session("s1", "u1"));
        GroupDispatch.Result held = dispatch.attempt(later, GroupDispatch.Origin.LIVE);
        assertEquals(DispatchStore.Refusal.BLOCKED, held.refusal(), "R-SPI-90: the destination may still apply the earlier send");
        clock.set(NOW + WINDOW + SKEW + 1);
        assertEquals(GroupDispatch.Kind.DELIVERED, dispatch.attempt(later, GroupDispatch.Origin.RELAY).kind());
        assertEquals(0, rows(), "the retry carries both groups");

        String rejected = record(clock.get(), user("u1"));
        destination = batch -> new GroupDispatch.Answer(503, null, null, "unavailable", true, null, null);
        assertEquals(GroupDispatch.Kind.FAILED, dispatch.attempt(rejected, GroupDispatch.Origin.LIVE).kind());
        assertNull(row(rejected).getRetryFence(), "nothing of a rejected send can apply later");
        destination = batch -> new GroupDispatch.Answer(200, null, null, null, true, null, null);
        List<SwitchyardBatch> sent = new ArrayList<>();
        destination = batch -> {
            sent.add(batch);
            return new GroupDispatch.Answer(200, null, null, null, true, null, null);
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

        assertEquals(1, inTransaction(em -> DispatchStore.retired(em, first, List.of(group), NOW)).groups());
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
        destination = batch -> new GroupDispatch.Answer(503, null, null, "unavailable", true, null, null);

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
        assertEquals(0, counter.counts(EPOCH).confirmed(), "R-STA-45: neither retries nor dead letters confirm anything");
        assertEquals(1, registry.get("switchyard.outbox.dead.lettered").counter().count(), "R-MET-27: the obligation of the dead letter");
    }

    // R-SPI-127, R-MET-37: a missing reference retries with the backoff, counted each time, until the ready time runs out
    @Test
    void aMissingReferenceRetriesWithTheBackoffAndBecomesADeadLetterAfterTheReadyTime() {
        String group = record(NOW, user("u1"));
        MissingReference missing = new MissingReference(MissingReference.Kind.REALM_ROLE, "admin");
        destination = batch -> new GroupDispatch.Answer(409, null, null, "the other cluster responded 409", true, null, null, missing);

        assertEquals(GroupDispatch.Kind.FAILED, dispatch.attempt(group, GroupDispatch.Origin.LIVE).kind());
        assertEquals(NOW + GroupDispatch.FIRST_BACKOFF_MILLIS, row(group).getDueAt());
        assertNull(row(group).getRetryFence(), "a certain failure");
        assertEquals("missing_reference realm_role admin", row(group).getReason());

        clock.set(NOW + 1_000);
        assertEquals(GroupDispatch.Kind.FAILED, dispatch.attempt(group, GroupDispatch.Origin.RELAY).kind());
        assertEquals(NOW + 2_000, row(group).getDueAt(), "the backoff grows with the time it has been failing");
        assertEquals(2, registry.get("switchyard.outbox.missing.reference.retries").tag("kind", "realm_role").counter().count());

        clock.set(NOW + MAX_RETRY);
        assertEquals(GroupDispatch.Kind.DEAD_LETTERED, dispatch.attempt(group, GroupDispatch.Origin.RELAY).kind());
        assertEquals(DispatchState.DEAD_LETTER, row(group).getState());
        assertEquals("missing_reference realm_role admin", row(group).getReason(), "the dead letter keeps what is missing");
        assertEquals(2, registry.get("switchyard.outbox.missing.reference.retries").tag("kind", "realm_role").counter().count());
    }

    @Test
    void aQueuedAcceptanceWaitsForItsConfirmationAndAPermanentRejectionDeadLetters() {
        view.set(recording(CaptureRoute.PROXY));
        queue.set("queue-1");
        String group = record(NOW, user("u1"));
        destination = batch -> new GroupDispatch.Answer(202, DeliveryOutcome.QUEUED, "queue-1", null, true, null, null);

        GroupDispatch.Result queued = dispatch.attempt(group, GroupDispatch.Origin.LIVE);

        assertEquals(GroupDispatch.Kind.QUEUED, queued.kind());
        assertEquals(DispatchState.QUEUED, row(group).getState());
        assertNull(row(group).getDueAt());
        assertEquals(0, counter.counts(EPOCH).confirmed(), "R-STA-45: the queue's acceptance confirms nothing");
        assertEquals(1, inTransaction(em -> DispatchStore.retired(em, queued.attemptId(), List.of(group), NOW)).groups(), "the delayed confirmation");

        String rejected = record(NOW, user("u1"));
        destination = batch -> new GroupDispatch.Answer(422, null, null, "unprocessable", true, null, null);
        assertEquals(GroupDispatch.Kind.DEAD_LETTERED, dispatch.attempt(rejected, GroupDispatch.Origin.LIVE).kind());
        assertEquals(DispatchState.DEAD_LETTER, row(rejected).getState());
    }

    /** R-SPI-115: a proxy send names the queue its order was checked against, and without one it waits for a node report. */
    @Test
    void aProxySendCarriesItsExpectedQueueAndAMismatchRetriesAfterARefresh() {
        view.set(recording(CaptureRoute.PROXY));
        String group = record(NOW, user("u1"));

        GroupDispatch.Result unknown = dispatch.attempt(group, GroupDispatch.Origin.LIVE);

        assertEquals(GroupDispatch.Kind.NO_QUEUE, unknown.kind());
        assertTrue(sent.isEmpty());
        assertEquals(DispatchState.PENDING, row(group).getState());
        assertNull(row(group).getAttemptId(), "nothing was claimed");
        assertEquals(java.util.Collections.singletonList(null), refreshed);

        queue.set("queue-1");
        destination = batch -> new GroupDispatch.Answer(409, null, "queue-2", "the controller responded 409", true, null, null);

        GroupDispatch.Result mismatch = dispatch.attempt(group, GroupDispatch.Origin.LIVE);

        assertEquals("queue-1", sent.getFirst().expectedQueue());
        assertEquals(GroupDispatch.Kind.FAILED, mismatch.kind());
        assertEquals(DispatchState.PENDING, row(group).getState());
        assertTrue(row(group).getDueAt() > clock.get(), "a certain failure retries after a backoff, not at once with the named queue");
        assertEquals("queue-2", refreshed.getLast());
    }

    /** R-SPI-107: an acceptance that commits after a node report replaced its queue is due again, as the replaced queue's sweep may have passed it. */
    @Test
    void anAcceptanceIntoAQueueReplacedMeanwhileIsDueAgain() {
        view.set(recording(CaptureRoute.PROXY));
        queue.set("queue-1");
        String group = record(NOW, user("u1"));
        destination = batch -> {
            queue.set("queue-2");
            return new GroupDispatch.Answer(202, DeliveryOutcome.QUEUED, "queue-1", null, true, null, null);
        };

        assertEquals(GroupDispatch.Kind.QUEUED, dispatch.attempt(group, GroupDispatch.Origin.LIVE).kind());

        assertEquals(DispatchState.PENDING, row(group).getState());
        assertEquals(NOW + REQUEST_TIMEOUT, row(group).getDueAt(), "D-387: the replaced queue may deliver it until its request timed out");
        assertEquals(NOW + REQUEST_TIMEOUT, row(group).getRetryFence());
    }

    /** R-SPI-107: a new queue, also the first one after a restart, makes every group accepted into another one due again, page by page. */
    @Test
    void aNewQueueMakesTheGroupsOfEveryOtherQueueDueAgain() {
        List<String> old = queuedIn("queue-1", 3);
        String singleUse = record(NOW, sealed(new SingleUsePut("code-1", NOW + 60_000, Map.of())));
        assertEquals(GroupDispatch.Kind.QUEUED, dispatch.attempt(singleUse, GroupDispatch.Origin.RELAY).kind());
        List<String> current = queuedIn("queue-2", 1);
        int[] wakes = {0};
        QueueRecovery restarted = recovery(() -> wakes[0]++);
        clock.set(NOW + 1_000);

        restarted.answered(restarted.beforeReport(), new NodeReply("queue-2", false, false, REQUEST_TIMEOUT, 1L));

        assertEquals("queue-2", restarted.current());
        long fence = NOW + 1_000 + REQUEST_TIMEOUT;
        assertEquals(fence, restarted.lostFence(NOW + 2_000), "D-387: from the time the node saw the new queue");
        for (String group : old) {
            assertEquals(DispatchState.PENDING, row(group).getState());
            assertEquals(fence, row(group).getDueAt(), "D-387: the replaced queue may still deliver it until its request timed out");
            assertEquals(fence, row(group).getRetryFence(), "and holds back the later changes of its owners");
            assertFalse(row(group).isNoRelease());
        }
        assertTrue(row(singleUse).isNoRelease(), "D-387: no lock holds back a late delivery of a single-use record");
        assertEquals(DispatchState.QUEUED, row(current.getFirst()).getState());
        assertEquals(1, wakes[0]);

        restarted.answered(restarted.beforeReport(), new NodeReply("queue-2", false, false, REQUEST_TIMEOUT, 1L));
        assertEquals(1, wakes[0], "the same queue again sweeps nothing");
    }

    /** R-SPI-107: a sweep that fails, as one whose statement the database cancelled, is repeated by the next reply for the same queue. */
    @Test
    void aFailedSweepIsRepeatedByTheNextReply() {
        String old = queuedIn("queue-1", 1).getFirst();
        int[] wakes = {0};
        boolean[] failing = {true};
        QueueRecovery restarted = new QueueRecovery(SOURCE, () -> EPOCH, new GroupDispatch.Transactions() {
            @Override
            public <T> T call(Function<EntityManager, T> work) {
                if (failing[0]) {
                    throw new IllegalStateException("canceling statement due to user request");
                }
                return inTransaction(work);
            }
        }, clock::get, 2, () -> {
        }, () -> wakes[0]++);

        assertThrows(IllegalStateException.class, () -> restarted.answered(restarted.beforeReport(), new NodeReply("queue-2", false, false, REQUEST_TIMEOUT, 1L)));
        assertEquals(DispatchState.QUEUED, row(old).getState());

        failing[0] = false;
        restarted.answered(restarted.beforeReport(), new NodeReply("queue-2", false, false, REQUEST_TIMEOUT, 1L));
        assertEquals(DispatchState.PENDING, row(old).getState());
        assertEquals(1, wakes[0]);
    }

    /**
     * R-SPI-117: only a fresh reply that finds the target ready and the direction idle retries the groups read before it, keeping their attempt
     * and obligations; an older reply, a busy direction or a settled group changes nothing, and two nodes reschedule a group once.
     */
    @Test
    void anIdleDirectionRetriesTheGroupsStrandedInItsQueue() {
        List<String> groups = queuedIn("queue-1", 2);
        String stranded = groups.getFirst();
        String settled = groups.getLast();
        String attempt = row(stranded).getAttemptId();
        List<String> obligations = obligations(stranded);
        int[] wakes = {0};
        QueueRecovery first = recovery(() -> wakes[0]++);
        QueueRecovery second = recovery(() -> wakes[0]++);
        first.answered(first.beforeReport(), new NodeReply("queue-1", false, false, REQUEST_TIMEOUT, 1L));
        second.answered(second.beforeReport(), new NodeReply("queue-1", false, false, REQUEST_TIMEOUT, 1L));

        QueueRecovery.Poll older = first.beforeReport();
        QueueRecovery.Poll newer = first.beforeReport();
        first.answered(newer, new NodeReply("queue-1", true, false, REQUEST_TIMEOUT, 1L));
        first.answered(older, new NodeReply("queue-1", true, true, REQUEST_TIMEOUT, 1L));
        assertEquals(DispatchState.QUEUED, row(stranded).getState(), "a busy direction, and then an older reply, retry nothing");

        QueueRecovery.Poll mine = first.beforeReport();
        QueueRecovery.Poll theirs = second.beforeReport();
        String settledBy = row(settled).getAttemptId();
        inTransaction(em -> DispatchStore.retired(em, settledBy, List.of(settled), NOW));
        first.answered(mine, new NodeReply("queue-1", true, true, REQUEST_TIMEOUT, 1L));
        long version = row(stranded).getVersion();
        second.answered(theirs, new NodeReply("queue-1", true, true, REQUEST_TIMEOUT, 1L));

        assertEquals(DispatchState.PENDING, row(stranded).getState());
        assertEquals(NOW, row(stranded).getDueAt());
        assertEquals(attempt, row(stranded).getAttemptId(), "a late outcome of the attempt still settles it");
        assertEquals(obligations, obligations(stranded));
        assertEquals(version, row(stranded).getVersion(), "the other node's reschedule found the group changed");
        assertNull(row(settled), "a settled group is not revived");
        assertEquals(1, wakes[0]);
    }

    /** R-SPI-76, D-384: once the nodes use the direct route, a change of an entity waits for its earlier change that a queue accepted until it is confirmed. */
    @Test
    void aDirectSendWaitsForAQueuedChangeOfItsOwnerUntilItIsConfirmed() {
        String queued = queuedIn("queue-1", 1).getFirst();
        String acceptedBy = row(queued).getAttemptId();
        view.set(recording(CaptureRoute.DIRECT));
        destination = batch -> new GroupDispatch.Answer(200, DeliveryOutcome.APPLIED, null, null, true, null, null);
        String later = record(NOW, user("queue-1-u0"));

        GroupDispatch.Result blocked = dispatch.attempt(later, GroupDispatch.Origin.LIVE);

        assertEquals(GroupDispatch.Kind.REFUSED, blocked.kind());
        assertEquals(1, sent.size(), "only the queued send left");
        assertEquals(DispatchState.PENDING, row(later).getState());

        inTransaction(em -> DispatchStore.retired(em, acceptedBy, List.of(queued), NOW));
        assertEquals(GroupDispatch.Kind.DELIVERED, dispatch.attempt(later, GroupDispatch.Origin.LIVE).kind());
        assertEquals(CaptureRoute.DIRECT, sent.getLast().route());
    }

    /** R-SPI-76, R-SPI-107, D-384: a queued change that a restarted controller lost goes directly, with the later change of its owner, in order. */
    @Test
    void aQueuedChangeThatTheControllerLostIsSentDirectlyBeforeTheLaterChangeOfItsOwner() {
        String queued = queuedIn("queue-1", 1).getFirst();
        view.set(recording(CaptureRoute.DIRECT));
        destination = batch -> new GroupDispatch.Answer(200, DeliveryOutcome.APPLIED, null, null, true, null, null);
        String later = record(NOW, user("queue-1-u0"));
        assertEquals(GroupDispatch.Kind.REFUSED, dispatch.attempt(later, GroupDispatch.Origin.LIVE).kind());

        QueueRecovery restarted = recovery(() -> {
        });
        restarted.answered(restarted.beforeReport(), new NodeReply("queue-2", false, false, REQUEST_TIMEOUT, 1L));
        assertEquals(DispatchState.PENDING, row(queued).getState(), "the lost acceptance is due again");
        assertEquals(DispatchStore.Refusal.NOT_DUE, dispatch.attempt(queued, GroupDispatch.Origin.RELAY).refusal(),
                "D-387: not before the replaced queue's request timed out");

        clock.set(NOW + REQUEST_TIMEOUT + 1);
        assertEquals(GroupDispatch.Kind.DELIVERED, dispatch.attempt(queued, GroupDispatch.Origin.RELAY).kind());

        Sent resent = sent.getLast();
        assertEquals(CaptureRoute.DIRECT, resent.route());
        assertEquals(List.of(queued, later).stream().sorted().toList(),
                resent.batch().items().stream().map(item -> item.groupId().toString()).distinct().toList(), "both in one batch, ordered by the claim");
        assertNull(row(queued));
        assertNull(row(later));
    }

    private QueueRecovery recovery(Runnable wake) {
        return new QueueRecovery(SOURCE, () -> EPOCH, this::inTransaction, clock::get, 2, () -> {
        }, wake);
    }

    /** Groups that one attempt sent into {@code incarnation}, each for its own user so that none blocks another. */
    private List<String> queuedIn(String incarnation, int count) {
        view.set(recording(CaptureRoute.PROXY));
        queue.set(incarnation);
        destination = batch -> new GroupDispatch.Answer(202, DeliveryOutcome.QUEUED, incarnation, null, true, null, null);
        List<String> groups = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String userId = incarnation + "-u" + i;
            users.put(userId, upsert(userId, userId));
            groups.add(record(NOW, user(userId)));
        }
        groups.forEach(group -> assertEquals(GroupDispatch.Kind.QUEUED, dispatch.attempt(group, GroupDispatch.Origin.RELAY).kind()));
        return groups.stream().sorted().toList();
    }

    /** D-376: each realm's batch settles its own groups, so an applied realm retires at once and one the attempt never reached retries. */
    @Test
    void eachRealmsBatchSettlesTheGroupsOfThatRealm() {
        view.set(recording(CaptureRoute.PROXY));
        queue.set("queue-1");
        String here = record(NOW, user("u1"));
        String there = record(NOW, user("u1", OTHER_REALM_ID));
        destination = batch -> REALM.equals(batch.realm()) ? new GroupDispatch.Answer(200, DeliveryOutcome.APPLIED, null, null, true, null, null)
                : new GroupDispatch.Answer(202, DeliveryOutcome.QUEUED, "queue-1", null, true, null, null);

        GroupDispatch.Result queued = dispatch.attempt(here, GroupDispatch.Origin.LIVE);

        assertEquals(GroupDispatch.Kind.QUEUED, queued.kind());
        assertEquals(Set.of(here, there), Set.copyOf(queued.groupIds()), "one attempt, a batch per realm");
        assertNull(row(here), "the applied realm's group retires without waiting for the other realm's callback");
        assertEquals(DispatchState.QUEUED, row(there).getState());

        users.put("u2", upsert("u2", "bob"));
        String notReached = record(NOW, user("u2"));
        String rejected = record(NOW, user("u2", OTHER_REALM_ID));
        destination = batch -> new GroupDispatch.Answer(503, null, null, null, true, null, null);

        assertEquals(GroupDispatch.Kind.FAILED, dispatch.attempt(notReached, GroupDispatch.Origin.LIVE).kind());
        assertEquals("rejected 503", row(rejected).getReason());
        assertEquals(DispatchState.PENDING, row(notReached).getState(), "the realm after the failed one was never sent");
        assertEquals(GroupDispatch.NOT_SENT, row(notReached).getReason());
    }

    // R-SPI-122: a returned batch parks the refused update, which never becomes a dead letter, and sends the rest at once
    @Test
    void aReturnedBatchParksTheRefusedUpdateAndSendsTheRestAtOnce() {
        String group = record(NOW, user("u1"), session("s1", "u1"));
        List<String> obligations = obligations(group);
        CrossingChange refusal = new CrossingChange(obligations.get(0), List.of("p1"), null, CrossingChange.Reason.SERVING);
        destination = batch -> new GroupDispatch.Answer(409, null, null, CrossingChange.Refusal.ERROR, true, List.of(refusal), null);

        GroupDispatch.Result result = dispatch.attempt(group, GroupDispatch.Origin.LIVE);

        assertEquals(GroupDispatch.Kind.RETURNED, result.kind());
        assertEquals(2, lockDeadlines.size(), "the return is settled under the guard's locks");
        assertEquals(DispatchState.PARKED, row(group).getState());
        assertEquals(Long.valueOf(NOW + REFRESH), row(group).getDueAt());
        assertEquals(List.of(obligations.get(0)), obligations(group));
        String moved = inTransaction(em -> em.find(SwitchyardObligationEntity.class, obligations.get(1)).getGroupId());
        assertPendingWithoutAttempt(moved, NOW);

        clock.set(NOW + MAX_RETRY + REFRESH);
        assertEquals(GroupDispatch.Kind.RETURNED, dispatch.attempt(group, GroupDispatch.Origin.RELAY).kind());
        assertEquals(DispatchState.PARKED, row(group).getState(), "a parked group never becomes a dead letter");
    }

    // R-APL-43: the lists of a confirmation are stored in the transaction that retires its group
    @Test
    void theListsOfAConfirmationAreStoredWithItsRetirement() {
        String group = record(NOW, user("u1"));
        String confirmed = obligations(group).get(0);
        UUID listed = UUID.randomUUID();
        destination = batch -> new GroupDispatch.Answer(200, DeliveryOutcome.APPLIED, null, null, true, null,
                List.of(new ApplyAnswer.Listing(confirmed, List.of(new ApplyAnswer.ListedAttempt(listed, List.of("p1"))))));

        assertEquals(GroupDispatch.Kind.DELIVERED, dispatch.attempt(group, GroupDispatch.Origin.LIVE).kind());

        assertNull(row(group));
        assertEquals(2, lockDeadlines.size());
        assertEquals(Long.valueOf(1), inTransaction(em -> em.createQuery("SELECT COUNT(l) FROM SwitchyardListedAttemptEntity l WHERE l.attemptId = :a"
                + " AND l.confirmedObligationId = :c", Long.class).setParameter("a", listed.toString()).setParameter("c", confirmed).getSingleResult()));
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
                            cipher.keyId(), NOW, null)))), NOW, NOW);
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
                return sessions.contains(sessionId) ? sessionOf(sessionId, userId) : new SessionLogout(sessionId, userId, null);
            }
        });
        return true;
    }

    private GroupDispatch.Answer send(GroupDispatch.Origin origin, CaptureRoute route, SwitchyardBatch batch, long deadline, long timeout, String expectedQueue,
            List<String> traceparents) {
        gateHeldAtSend.add(gateHeld.get());
        sent.add(new Sent(route, batch, deadline, timeout, clock.get(), expectedQueue, traceparents));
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
                json(new OutboxEntries.Snapshot(userId, null, null, null)), null);
    }

    private static Member session(String sessionId, String userId) {
        return session(sessionId, userId, null);
    }

    private static Member session(String sessionId, String userId, String traceparent) {
        return group -> new DispatchStore.NewObligation(UUID.randomUUID().toString(), REALM_ID, SessionSync.TYPE, OwnerKeys.session(sessionId),
                OwnerKeys.user(userId), json(new OutboxEntries.Snapshot(userId, sessionId, false, traceparent)), null);
    }

    private Member sealed(SwitchyardPayload payload) {
        return sealed(payload, null);
    }

    private Member sealed(SwitchyardPayload payload, String traceparent) {
        return group -> {
            String obligation = UUID.randomUUID().toString();
            SwitchyardItem item = cipher.seal(SwitchyardBatch.SCHEMA_VERSION, REALM, VERSION, EPOCH, obligation, UUID.fromString(group), payload);
            OutboxEntries.Owner owner = OutboxEntries.owner(payload);
            return new DispatchStore.NewObligation(obligation, REALM_ID, item.type(), owner.key(), owner.container(), json(item),
                    json(new WriterCapture.SealedHeader(SwitchyardBatch.SCHEMA_VERSION, REALM, VERSION, cipher.keyId(), NOW, traceparent)));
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

    private static UserUpsert upsert(String userId, String username) {
        return new UserUpsert(userId, username, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null);
    }

    private static SessionSync sessionOf(String sessionId, String userId) {
        return new SessionSync(sessionId, userId, null, null, null, null, null, null, null, Map.of(), List.of(), null);
    }
}
