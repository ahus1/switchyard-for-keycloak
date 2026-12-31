// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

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
import org.keycloak.switchyard.common.ApplyAnswer.ListedAttempt;
import org.keycloak.switchyard.common.ApplyAnswer.Listing;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DecisionAnswer;
import org.keycloak.switchyard.common.FederatedUserUpsert;
import org.keycloak.switchyard.common.RoutingDecision;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.common.SingleUseRemove;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.TokenRevoke;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserUpsert;
import org.keycloak.switchyard.spi.outbox.OutboxEntries;
import org.keycloak.switchyard.spi.store.DispatchStore;
import org.keycloak.switchyard.spi.store.DispatchStore.NewObligation;
import org.keycloak.switchyard.spi.store.StateStore;
import org.keycloak.switchyard.spi.store.StateStore.Site;
import org.keycloak.switchyard.spi.store.SwitchyardJpaEntityProviderFactory;
import org.switchyardforkeycloak.spi.store.DispatchState;
import org.switchyardforkeycloak.spi.store.SwitchyardDispatchEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardStateEntity;

/**
 * Settles or marks the target's own obligations that an applied item replaces, and lists and repeats the attempts with an open send, on the
 * changelog's schema in H2 (R-APL-42).
 */
class SettleTest {

    private static final String EPOCH = "11111111-1111-1111-1111-111111111111";
    private static final String REALM = "realm-id";
    private static final ClusterName TARGET = ClusterName.BLUE;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long NOW = 1_000_000L;

    private Connection keepAlive;
    private SessionFactory factory;

    @BeforeEach
    void open() throws Exception {
        String url = "jdbc:h2:mem:settle-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=2000";
        keepAlive = DriverManager.getConnection(url);
        var database = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(keepAlive));
        database.setDatabaseChangeLogTableName("DATABASECHANGELOG_SWITCHYARD");
        database.setDatabaseChangeLogLockTableName("DATABASECHANGELOGLOCK_SWITCHYARD");
        new Liquibase(SwitchyardJpaEntityProviderFactory.CHANGELOG, new ClassLoaderResourceAccessor(), database).update("");
        Configuration configuration = new Configuration().setProperty("hibernate.connection.url", url);
        SwitchyardJpaEntityProviderFactory.ENTITIES.forEach(configuration::addAnnotatedClass);
        factory = configuration.buildSessionFactory();
        // a standby target, whose own updates refuse nothing, so every item applies
        recording(ClusterName.GREEN);
    }

    @AfterEach
    void close() throws Exception {
        factory.close();
        keepAlive.close();
    }

    @Test
    void aReplacedObligationWithoutAnOpenSendIsSettledWithItsReleaseAndOwners() {
        String user = own(update("t1", upsert("u1")));
        String session = own(update("t2", sync("s1", "u1", null)));
        String put = own(update("t3", new SingleUsePut("k1", 1L, null)));
        dispatch(user, row -> {
            row.setAttemptId(UUID.randomUUID().toString());
            row.setRetryFence(NOW - 1);
        });
        dispatch(put, row -> row.setState(DispatchState.DEAD_LETTER));

        assertEquals(List.of(), apply(UUID.randomUUID(), item("a", upsert("u1")), item("b", new SingleUsePut("k1", 2L, null))),
                "a failed attempt past its fence and a dead letter have no open send");

        assertEquals(List.of("t2"), obligations(), "a user's upsert does not replace its sessions");
        assertNull(dispatchRow(user), "an empty group goes");
        assertNull(dispatchRow(put));
        assertEquals(List.of("t1", "t3"), releases());
        assertEquals(0L, count("SELECT count(o) FROM SwitchyardOwnerEntity o WHERE o.obligationId IN ('t1', 't3')"));
        assertEquals(DispatchState.PENDING, dispatchRow(session).getState());
    }

    @Test
    void aReplacedObligationWithAnOpenSendIsMarkedAndListed() {
        UUID inFlight = UUID.randomUUID();
        UUID queued = UUID.randomUUID();
        UUID fenced = UUID.randomUUID();
        UUID singleUse = UUID.randomUUID();
        attempt(own(update("t1", sync("s1", "u1", null)), update("t5", upsert("u1"))), inFlight, DispatchState.IN_FLIGHT, null);
        attempt(own(update("t2", sync("s1", "u1", null))), queued, DispatchState.QUEUED, null);
        attempt(own(update("t3", sync("s1", "u1", null))), fenced, DispatchState.PENDING, NOW + 1);
        String noRelease = own(update("t4", new SingleUsePut("k1", 1L, null)));
        attempt(noRelease, singleUse, DispatchState.PENDING, null);
        dispatch(noRelease, row -> row.setNoRelease(true));

        List<Listing> listed = apply(UUID.randomUUID(), item("a", sync("s1", "u1", null)), item("b", new SingleUsePut("k1", 2L, null)));

        assertEquals(List.of(new Listing("a", sorted(new ListedAttempt(inFlight, List.of("t1")), new ListedAttempt(queued, List.of("t2")),
                new ListedAttempt(fenced, List.of("t3")))), new Listing("b", List.of(new ListedAttempt(singleUse, List.of("t4"))))), listed);
        assertEquals(List.of("t1", "t2", "t3", "t4", "t5"), obligations(), "nothing with an open send is deleted");
        assertEquals(List.of("t1", "t2", "t3", "t4"), marked(), "the user's upsert in the same group is not replaced");
        assertEquals(List.of(), releases());
    }

    @Test
    void theTargetsEndsAreNeverSettledAndAnEndSettlesWhatItCovers() {
        String group = own(update("t1", sync("s1", "u1", null)), update("t2", sync("s1", "u1", true)), end("e1", new SessionLogout("s9", "u1", null)));
        own(update("t3", upsert("u2")), update("t4", sync("s2", "u2", true)), end("e2", new UserDelete("u3")));
        own(update("t5", new SingleUsePut("k1", 1L, null)), end("e3", new SingleUseRemove("k2")));

        assertEquals(List.of(), apply(UUID.randomUUID(), item("a", new SessionLogout("s1", "u1", null)), item("b", new UserDelete("u2")),
                item("c", new SingleUseRemove("k1")), item("d", new SessionLogout("s9", "u1", null)), item("e", new UserDelete("u3")),
                item("f", new SingleUseRemove("k2"))));

        assertEquals(List.of("e1", "e2", "e3", "t2"), obligations(), "the offline session is another entity; the ends stay");
        assertEquals(List.of("t1", "t3", "t4", "t5"), releases());
        assertEquals(DispatchState.PENDING, dispatchRow(group).getState());
    }

    @Test
    void theListIsStoredWithTheReceiptAndRepeatedForACopy() {
        UUID mine = UUID.randomUUID();
        attempt(own(update("t1", upsert("u1"))), mine, DispatchState.IN_FLIGHT, null);
        UUID attempt = UUID.randomUUID();
        List<Listing> expected = List.of(new Listing("a", List.of(new ListedAttempt(mine, List.of("t1")))));

        assertEquals(expected, apply(attempt, item("a", upsert("u1")), item("b", upsert("u5"))));
        assertEquals(1L, count("SELECT count(l) FROM SwitchyardReceiptListEntity l"), "a row per listed obligation");

        assertEquals(expected, apply(attempt, item("a", upsert("u1")), item("b", upsert("u5"))), "a copy of the batch");
        assertEquals(expected, apply(UUID.randomUUID(), item("a", upsert("u1"))), "a copy in another attempt");
        assertEquals(1L, count("SELECT count(l) FROM SwitchyardReceiptListEntity l"), "a copy stores nothing more");
    }

    @Test
    void aParkedGroupThatKeepsObligationsIsMadeDue() {
        String parked = own(update("t1", upsert("u1")), update("t2", upsert("u9")));
        dispatch(parked, row -> {
            row.setState(DispatchState.PARKED);
            row.setDueAt(NOW + 60_000);
        });

        apply(UUID.randomUUID(), item("a", upsert("u1")));

        SwitchyardDispatchEntity row = dispatchRow(parked);
        assertEquals(DispatchState.PARKED, row.getState());
        assertEquals(NOW, row.getDueAt());
        assertEquals(List.of("t2"), obligations());
        assertFalse(marked().contains("t2"));
        assertTrue(releases().contains("t1"));
    }

    // R-SPI-122: the apply of an entity's change wakes the parked groups of the entity, even those it does not replace
    // R-SPI-123, A-106, D-403
    @Test
    void aRecordedUpdateSettlesTheClustersEarlierUpdatesOfItsEntityDeadLettersIncluded() {
        String deadLetter = own(update("t1", upsert("u1")));
        dispatch(deadLetter, row -> row.setState(DispatchState.DEAD_LETTER));
        own(update("t2", federated("u1")), update("t3", sync("s1", "u1", null)));
        attempt(own(update("t4", sync("s1", "u1", true))), UUID.randomUUID(), DispatchState.IN_FLIGHT, null);
        own(update("t5", sync("s1", "u1", null)), update("t6", new SingleUsePut("k1", 1L, null)), end("t7", new TokenRevoke("j1", 1L)));
        String unreadable = own(update("t8", sync("s2", "u1", null)));
        inTransaction(em -> em.createQuery("UPDATE SwitchyardObligationEntity b SET b.sealedItem = 'not json' WHERE b.obligationId = 't8'")
                .executeUpdate());

        int settled = inTransaction(em -> Settling.atRecording(em, TARGET, EPOCH, REALM, List.of(),
                List.of(snapshot(upsert("u1")), snapshot(sync("s1", "u1", true)), snapshot(sync("s2", "u1", null))), NOW));

        assertEquals(3, settled, "both user kinds, the marked offline sync; the online syncs, the put, the revoke and the unreadable form stay");
        assertNull(dispatchRow(deadLetter), "a dead letter of the user settles");
        assertEquals(List.of("t3", "t4", "t5", "t6", "t7", "t8"), obligations());
        assertEquals(List.of("t4"), marked(), "the offline sync in flight is marked");
        assertEquals(List.of("t1", "t2"), releases());
        assertEquals(DispatchState.PENDING, dispatchRow(unreadable).getState());
    }

    @Test
    void anApplyWakesTheParkedGroupsOfItsEntity() {
        String parked = own(update("t1", sync("s1", "u1", null)));
        String elsewhere = own(update("t2", upsert("u9")));
        for (String group : List.of(parked, elsewhere)) {
            dispatch(group, row -> {
                row.setState(DispatchState.PARKED);
                row.setDueAt(NOW + 60_000);
            });
        }

        apply(UUID.randomUUID(), item("a", upsert("u1")));

        assertEquals(List.of("t1", "t2"), obligations(), "a user's upsert does not replace its sessions");
        assertEquals(NOW, dispatchRow(parked).getDueAt());
        assertEquals(NOW + 60_000, dispatchRow(elsewhere).getDueAt());
    }

    private record Obligation(String id, SwitchyardPayload payload) {
    }

    private static Obligation update(String id, SwitchyardPayload payload) {
        return new Obligation(id, payload);
    }

    private static Obligation end(String id, SwitchyardPayload payload) {
        return new Obligation(id, payload);
    }

    private static Obligation item(String id, SwitchyardPayload payload) {
        return new Obligation(id, payload);
    }

    private static List<ListedAttempt> sorted(ListedAttempt... attempts) {
        List<ListedAttempt> list = new ArrayList<>(List.of(attempts));
        list.sort((a, b) -> a.attemptId().toString().compareTo(b.attemptId().toString()));
        return list;
    }

    private static UserUpsert upsert(String userId) {
        return new UserUpsert(userId, "name", null, null, null, null, true, 1L, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null);
    }

    private static FederatedUserUpsert federated(String userId) {
        return new FederatedUserUpsert(userId, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    // the obligation a recording transaction records for a user's or session's snapshot
    private static NewObligation snapshot(SwitchyardPayload payload) {
        OutboxEntries.Owner owner = OutboxEntries.owner(payload);
        String body = payload instanceof SessionSync s ? json(new OutboxEntries.Snapshot(s.userId(), s.sessionId(), s.offline(), null))
                : json(new OutboxEntries.Snapshot(payload.userId(), null, null, null));
        return new NewObligation(UUID.randomUUID().toString(), REALM, SwitchyardItem.typeOf(payload), owner.key(), owner.container(), body, null);
    }

    private static SessionSync sync(String sessionId, String userId, Boolean offline) {
        return new SessionSync(sessionId, userId, "name", null, null, null, 1, 1, null, null, null, offline);
    }

    // the target's own obligations as its capture records them: snapshots of syncs and upserts, sealed items of everything else
    private String own(Obligation... obligations) {
        String group = UUID.randomUUID().toString();
        List<NewObligation> recorded = new ArrayList<>();
        for (Obligation obligation : obligations) {
            OutboxEntries.Owner owner = OutboxEntries.owner(obligation.payload);
            String type = SwitchyardItem.typeOf(obligation.payload);
            String body = switch (obligation.payload) {
                case SessionSync s -> json(new OutboxEntries.Snapshot(s.userId(), s.sessionId(), s.offline(), null));
                case UserUpsert u -> json(new OutboxEntries.Snapshot(u.userId(), null, null, null));
                case FederatedUserUpsert u -> json(new OutboxEntries.Snapshot(u.userId(), null, null, null));
                default -> json(SwitchyardItem.of(obligation.payload, null, null, obligation.id, UUID.fromString(group)));
            };
            recorded.add(new NewObligation(obligation.id, REALM, type, owner.key(), owner.container(), body, null));
        }
        inTransaction(em -> {
            DispatchStore.record(em, TARGET, EPOCH, group, recorded, 1L, 1L);
            return null;
        });
        return group;
    }

    private void attempt(String group, UUID attempt, DispatchState state, Long fence) {
        dispatch(group, row -> {
            row.setState(state);
            row.setAttemptId(attempt.toString());
            row.setRetryFence(fence);
        });
    }

    private void dispatch(String group, Consumer<SwitchyardDispatchEntity> change) {
        inTransaction(em -> {
            change.accept(em.find(SwitchyardDispatchEntity.class, group));
            return null;
        });
    }

    private SwitchyardDispatchEntity dispatchRow(String group) {
        return inTransaction(em -> em.find(SwitchyardDispatchEntity.class, group));
    }

    private List<String> obligations() {
        return inTransaction(em -> em.createQuery("SELECT b.obligationId FROM SwitchyardObligationEntity b ORDER BY b.obligationId", String.class)
                .getResultList());
    }

    private List<String> marked() {
        return inTransaction(em -> em.createQuery("SELECT b.obligationId FROM SwitchyardObligationEntity b WHERE b.settleOnOutcome = true"
                + " ORDER BY b.obligationId", String.class).getResultList());
    }

    private List<String> releases() {
        return inTransaction(em -> em.createQuery("SELECT r.obligationId FROM SwitchyardReleaseEntity r WHERE r.sourceCluster = :self"
                + " AND r.dueAt = :now ORDER BY r.obligationId", String.class).setParameter("self", TARGET).setParameter("now", NOW).getResultList());
    }

    private long count(String query) {
        return inTransaction(em -> em.createQuery(query, Long.class).getSingleResult());
    }

    // what the apply does around the effects: admit with the receipts, then settle the applied items, as ApplyResource does
    private List<Listing> apply(UUID attempt, Obligation... items) {
        UUID group = UUID.randomUUID();
        List<SwitchyardPayload> payloads = new ArrayList<>();
        List<SwitchyardItem> sealed = new ArrayList<>();
        for (Obligation item : items) {
            payloads.add(item.payload);
            sealed.add(SwitchyardItem.of(item.payload, null, null, item.id, group));
        }
        SwitchyardBatch batch = new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.GREEN, "26.8.3", "key", "realm",
                1L, List.of(), List.of(), null, sealed, null, EPOCH, attempt);
        return inTransaction(em -> {
            ReceiptGate.Admitted admitted = ReceiptGate.INSTANCE.admit(em, REALM, batch,
                    positions -> CrossingRefusals.check(em, TARGET, REALM, batch, sealed, payloads, positions));
            List<Integer> applied = new ArrayList<>();
            for (int i = 0; i < items.length; i++) {
                if (!admitted.skip().contains(i)) {
                    applied.add(i);
                }
            }
            List<Listing> listed = new ArrayList<>(admitted.stored());
            listed.addAll(Settling.settle(em, TARGET, REALM, batch, sealed, payloads, applied, NOW, replaced -> {
            }));
            return listed;
        });
    }

    private long generation;

    // the stored decision of the target, which serves when it is the destination; the epoch starts on the target and moves in later generations
    private void recording(ClusterName destination) {
        if (generation == 0) {
            decide(TARGET);
            inTransaction(em -> {
                SwitchyardStateEntity entity = em.find(SwitchyardStateEntity.class, SwitchyardStateEntity.SINGLETON);
                entity.setCloneMarker(UUID.randomUUID().toString());
                entity.setCloneMarkedAt(1L);
                entity.setCloneVerified(true);
                return null;
            });
        }
        if (destination != TARGET || generation > 1) {
            decide(destination);
        }
    }

    private void decide(ClusterName destination) {
        long next = ++generation;
        StateStore.Result result = inTransaction(em -> StateStore.commit(em, new RoutingDecision(next, destination, CaptureState.RECORDING,
                CaptureRoute.PROXY, EPOCH, null, null, null), Site.COMMIT, TARGET, next));
        assertEquals(DecisionAnswer.Outcome.COMMITTED, result.outcome());
        assertEquals(destination, result.state().destination());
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
            try {
                T result = work.apply(em);
                em.getTransaction().commit();
                return result;
            } catch (RuntimeException e) {
                if (em.getTransaction().isActive()) {
                    em.getTransaction().rollback();
                }
                throw e;
            }
        }
    }
}
