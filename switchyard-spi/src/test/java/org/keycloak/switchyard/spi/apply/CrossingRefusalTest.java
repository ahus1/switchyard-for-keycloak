// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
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
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CrossingChange;
import org.keycloak.switchyard.common.CrossingChange.Reason;
import org.keycloak.switchyard.common.DecisionAnswer;
import org.keycloak.switchyard.common.RoutingDecision;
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
import org.keycloak.switchyard.spi.store.DispatchStore.NewObligation;
import org.keycloak.switchyard.spi.store.StateStore;
import org.keycloak.switchyard.spi.store.StateStore.Site;
import org.keycloak.switchyard.spi.store.SwitchyardJpaEntityProviderFactory;
import org.switchyardforkeycloak.spi.store.DispatchState;
import org.switchyardforkeycloak.spi.store.SwitchyardDispatchEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardListedAttemptEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardStateEntity;

/** Refuses the updates of a batch that cross a change of the target, before any receipt, on the changelog's schema in H2 (R-APL-40 to R-APL-43). */
class CrossingRefusalTest {

    private static final String EPOCH = "11111111-1111-1111-1111-111111111111";
    private static final String REALM = "realm-id";
    private static final ClusterName TARGET = ClusterName.BLUE;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private Connection keepAlive;
    private SessionFactory factory;

    @BeforeEach
    void open() throws Exception {
        String url = "jdbc:h2:mem:crossings-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=2000";
        keepAlive = DriverManager.getConnection(url);
        var database = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(keepAlive));
        database.setDatabaseChangeLogTableName("DATABASECHANGELOG_SWITCHYARD");
        database.setDatabaseChangeLogLockTableName("DATABASECHANGELOGLOCK_SWITCHYARD");
        new Liquibase(SwitchyardJpaEntityProviderFactory.CHANGELOG, new ClassLoaderResourceAccessor(), database).update("");
        Configuration configuration = new Configuration().setProperty("hibernate.connection.url", url);
        SwitchyardJpaEntityProviderFactory.ENTITIES.forEach(configuration::addAnnotatedClass);
        factory = configuration.buildSessionFactory();
    }

    @AfterEach
    void close() throws Exception {
        factory.close();
        keepAlive.close();
    }

    @Test
    void anEndOfTheTargetRefusesTheUpdatesItCoversInTheSameFormAndNoReceiptIsStored() {
        recording(ClusterName.GREEN);
        own(end("e1", new SessionLogout("s1", "u1", null)), end("e2", new UserDelete("u2")), end("e3", new SingleUseRemove("k1")));

        Crossing refused = admit(update("a", sync("s1", "u1", null)), update("b", sync("s1", "u1", true)), update("c", upsert("u2")),
                update("d", sync("s9", "u2", null)), update("e", new SingleUsePut("k1", 1L, null)), update("f", upsert("u3")));

        assertEquals(List.of(new CrossingChange("a", List.of("e1"), null, Reason.END), new CrossingChange("c", List.of("e2"), null, Reason.END),
                new CrossingChange("d", List.of("e2"), null, Reason.END), new CrossingChange("e", List.of("e3"), null, Reason.END)),
                refused.changes, "the offline session and the other user are other entities");
        assertEquals(0, receipts());
    }

    @Test
    void aDeadLetterEndStillRefuses() {
        recording(ClusterName.BLUE);
        deadLetter(own(end("e1", new UserDelete("u1"))));

        assertEquals(List.of(new CrossingChange("a", List.of("e1"), null, Reason.END)), admit(update("a", upsert("u1"))).changes);
    }

    @Test
    void anUpdateOfTheTargetRefusesOnlyWhileItServesAndNotAsADeadLetter() {
        own(update("t1", upsert("u1")));
        deadLetter(own(update("t2", upsert("u2"))));
        recording(ClusterName.GREEN);
        assertEquals(Set.of(), admitted(update("a", upsert("u1")), update("b", upsert("u2"))), "a standby's own update never refuses");

        recording(ClusterName.BLUE);
        assertEquals(List.of(new CrossingChange("c", List.of("t1"), null, Reason.SERVING)),
                admit(update("c", upsert("u1")), update("d", upsert("u2"))).changes, "the serving cluster's change wins, unless a dead letter");
    }

    @Test
    void anEndBeforeAServingUpdateAndAListedAttemptLast() {
        recording(ClusterName.BLUE);
        own(update("t1", upsert("u1")), end("e1", new UserDelete("u1")));
        UUID attempt = UUID.randomUUID();
        listed(attempt, "b", "c1");

        assertEquals(List.of(new CrossingChange("a", List.of("e1"), null, Reason.END), new CrossingChange("b", List.of(), "c1", Reason.LISTED)),
                admit(attempt, update("a", upsert("u1")), update("b", upsert("u5"))).changes);
        assertEquals(Set.of(), admitted(update("b", upsert("u5"))), "another attempt's copy is not listed");
    }

    @Test
    void anEndInTheBatchIsNeverRefused() {
        recording(ClusterName.BLUE);
        own(update("t1", sync("s1", "u1", null)), end("e1", new UserDelete("u1")), update("t2", new SingleUsePut("k1", 1L, null)));

        assertEquals(Set.of(), admitted(update("a", new SessionLogout("s1", "u1", null)), update("b", new UserDelete("u1")),
                update("c", new SingleUseRemove("k1"))));
        assertEquals(3, receipts());
    }

    private record Obligation(String id, SwitchyardPayload payload) {
    }

    private static final class Crossing {
        final List<CrossingChange> changes;

        Crossing(List<CrossingChange> changes) {
            this.changes = changes;
        }
    }

    private static Obligation update(String id, SwitchyardPayload payload) {
        return new Obligation(id, payload);
    }

    private static Obligation end(String id, SwitchyardPayload payload) {
        return new Obligation(id, payload);
    }

    private static UserUpsert upsert(String userId) {
        return new UserUpsert(userId, "name", null, null, null, null, true, 1L, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null);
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

    private void deadLetter(String group) {
        inTransaction(em -> {
            em.find(SwitchyardDispatchEntity.class, group).setState(DispatchState.DEAD_LETTER);
            return null;
        });
    }

    private void listed(UUID attempt, String obligationId, String confirmed) {
        inTransaction(em -> {
            SwitchyardListedAttemptEntity row = new SwitchyardListedAttemptEntity();
            row.setEpoch(EPOCH);
            row.setRealmId(REALM);
            row.setAttemptId(attempt.toString());
            row.setObligationId(obligationId);
            row.setSourceCluster(TARGET);
            row.setConfirmedObligationId(confirmed);
            row.setOwnerKey(OwnerKeys.user("u5"));
            em.persist(row);
            return null;
        });
    }

    private Crossing admit(Obligation... items) {
        return admit(UUID.randomUUID(), items);
    }

    private Crossing admit(UUID attempt, Obligation... items) {
        CrossingRefusals.Refused refused = assertThrows(CrossingRefusals.Refused.class, () -> admitted(attempt, items));
        return new Crossing(refused.changes());
    }

    // the skipped positions, which a receipt already covers
    private Set<Integer> admitted(Obligation... items) {
        return admitted(UUID.randomUUID(), items);
    }

    private Set<Integer> admitted(UUID attempt, Obligation... items) {
        UUID group = UUID.randomUUID();
        List<SwitchyardPayload> payloads = new ArrayList<>();
        List<SwitchyardItem> sealed = new ArrayList<>();
        for (Obligation item : items) {
            payloads.add(item.payload);
            sealed.add(SwitchyardItem.of(item.payload, null, null, item.id, group));
        }
        SwitchyardBatch batch = new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.GREEN, "26.8.3", "key", "realm",
                1L, List.of(), List.of(), null, sealed, null, EPOCH, attempt);
        return inTransaction(em -> ReceiptGate.INSTANCE.admit(em, REALM, batch,
                positions -> CrossingRefusals.check(em, TARGET, REALM, batch, sealed, payloads, positions)).skip());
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

    private long receipts() {
        return inTransaction(em -> em.createQuery("SELECT count(r) FROM SwitchyardReceiptEntity r", Long.class).getSingleResult());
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
