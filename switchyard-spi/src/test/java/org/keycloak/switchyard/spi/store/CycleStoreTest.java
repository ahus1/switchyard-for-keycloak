// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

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
import org.keycloak.switchyard.common.RoutingDecision;
import org.keycloak.switchyard.spi.store.CycleStore.Pass;
import org.keycloak.switchyard.spi.store.DispatchStore.NewObligation;
import org.keycloak.switchyard.spi.store.StateStore.Site;
import org.switchyardforkeycloak.spi.store.CutState;
import org.switchyardforkeycloak.spi.store.DispatchState;
import org.switchyardforkeycloak.spi.store.SwitchyardCutEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardCutMemberEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardDispatchEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardListedAttemptEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardReceiptEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardReceiptListEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardReleaseEntity;

/** Isolates a clone from the other source's work and cleans ended cycles on the changelog's schema in H2 (R-SPI-85, R-SPI-105, R-SPI-116). */
class CycleStoreTest {

    private static final ClusterName BLUE = ClusterName.BLUE;
    private static final ClusterName GREEN = ClusterName.GREEN;
    private static final String EPOCH = "11111111-1111-1111-1111-111111111111";
    private static final String NEXT_EPOCH = "22222222-2222-2222-2222-222222222222";
    private static final String REALM = "realm";
    private static final long NOW = 1_000_000;

    private Connection keepAlive;
    private SessionFactory factory;

    @BeforeEach
    void open() throws Exception {
        String url = "jdbc:h2:mem:cycle-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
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
    void aCloneTurnsTheOriginalSourcesWorkIntoReceiptsAndKeepsItsOwn() {
        decide(new RoutingDecision(2, BLUE, CaptureState.RECORDING, CaptureRoute.PROXY, EPOCH, null, null, null), BLUE);
        String pending = group(BLUE, EPOCH, "b1", "user:u1");
        String dead = group(BLUE, EPOCH, "b2", "user:u2");
        inTransaction(em -> {
            em.find(SwitchyardDispatchEntity.class, dead).setState(DispatchState.DEAD_LETTER);
            return null;
        });
        cut(BLUE, EPOCH, "b1");
        String own = group(GREEN, EPOCH, "g1", "user:u1");
        release(BLUE, EPOCH, "b0");
        listed(BLUE, EPOCH, "g-attempt", "g0", "b0");
        CaptureRecord cloned = inTransaction(em -> StateStore.read(em).orElseThrow());

        int copied = inTransaction(em -> CycleStore.isolateClone(em, GREEN));

        assertEquals(2, copied, "both copied entries, the dead letter included");
        assertEquals(Set.of(EPOCH + " BLUE realm b1", EPOCH + " BLUE realm b2"), receipts());
        assertEquals(Set.of("g1"), obligations());
        assertEquals(Set.of(own), dispatches(), "neither " + pending + " nor " + dead + " can be claimed");
        assertEquals(Set.of("user:u1 g1"), owners());
        assertEquals(0, count("SwitchyardCutEntity") + count("SwitchyardCutMemberEntity"));
        assertEquals(0, count("SwitchyardReleaseEntity") + count("SwitchyardListedAttemptEntity"), "the original's releases and lists");
        assertEquals(cloned, inTransaction(em -> StateStore.read(em).orElseThrow()), "the inherited state and marker stay");
        assertEquals(List.of(own), inTransaction(em -> DispatchStore.due(em, GREEN, EPOCH, 0, NOW, 10)));
        assertEquals(0, (int) inTransaction(em -> CycleStore.isolateClone(em, GREEN)), "a restart finds nothing more to isolate");
    }

    @Test
    void anExistingReceiptIsKeptOnce() {
        decide(new RoutingDecision(2, BLUE, CaptureState.RECORDING, CaptureRoute.PROXY, EPOCH, null, null, null), BLUE);
        group(BLUE, EPOCH, "b1", null);
        receipt(EPOCH, BLUE, "b1");

        assertEquals(1, (int) inTransaction(em -> CycleStore.isolateClone(em, GREEN)));

        assertEquals(Set.of(EPOCH + " BLUE realm b1"), receipts());
    }

    @Test
    void whileRecordingCleanupRemovesEndedCyclesInBoundedPassesAndKeepsTheRunningOne() {
        decide(new RoutingDecision(2, BLUE, CaptureState.RECORDING, CaptureRoute.PROXY, NEXT_EPOCH, null, null, null), BLUE);
        group(BLUE, EPOCH, "old-1", "user:u1");
        group(BLUE, EPOCH, "old-2", "user:u2");
        cut(BLUE, EPOCH, "old-1");
        receipt(EPOCH, GREEN, "r-old");
        receiptList(EPOCH, GREEN, "r-old", "b-attempt", "old-1");
        listed(BLUE, EPOCH, "g-attempt", "g-old", "old-2");
        release(BLUE, EPOCH, "old-0");
        String running = group(BLUE, NEXT_EPOCH, "new-1", "user:u1");
        cut(BLUE, NEXT_EPOCH, "new-1");
        receipt(NEXT_EPOCH, GREEN, "r-new");
        receiptList(NEXT_EPOCH, GREEN, "r-new", "b-attempt", "new-1");
        listed(BLUE, NEXT_EPOCH, "g-attempt", "g-new", "new-1");
        release(BLUE, NEXT_EPOCH, "new-0");

        Pass first = inTransaction(em -> CycleStore.cleanEnded(em, 1));
        Pass last = CycleStore.clean(this::inTransaction, 1, 10);

        assertEquals(new Pass(1, 1, 1, 2, 1, true), first);
        assertFalse(last.more());
        assertEquals(Set.of("new-1"), obligations());
        assertEquals(Set.of(running), dispatches());
        assertEquals(Set.of("user:u1 new-1"), owners());
        assertEquals(Set.of(NEXT_EPOCH + " GREEN realm r-new"), receipts());
        assertEquals(1, count("SwitchyardCutEntity"));
        assertEquals(1, count("SwitchyardCutMemberEntity"));
        assertEquals(Set.of(NEXT_EPOCH), strings("SELECT l.epoch FROM SwitchyardReceiptListEntity l"));
        assertEquals(Set.of("g-new"), strings("SELECT l.obligationId FROM SwitchyardListedAttemptEntity l"));
        assertEquals(Set.of("new-0"), strings("SELECT r.obligationId FROM SwitchyardReleaseEntity r"));
        assertEquals(2L, (long) inTransaction(em -> StateStore.read(em).orElseThrow().generation()), "the routing decision stays");
    }

    @Test
    void whileSleepingCleanupRemovesEveryCycleIncludingALateCommit() {
        decide(new RoutingDecision(2, BLUE, CaptureState.RECORDING, CaptureRoute.PROXY, EPOCH, null, null, null), BLUE);
        group(BLUE, EPOCH, "o1", "user:u1");
        String dead = group(BLUE, EPOCH, "o2", "user:u2");
        inTransaction(em -> {
            em.find(SwitchyardDispatchEntity.class, dead).setState(DispatchState.DEAD_LETTER);
            return null;
        });
        receipt(EPOCH, GREEN, "r1");
        decide(new RoutingDecision(3, GREEN, CaptureState.SLEEPING, CaptureRoute.PROXY, null, null, null, null, EPOCH), BLUE);

        CycleStore.clean(this::inTransaction, 100, 10);
        assertEquals(0, count("SwitchyardObligationEntity") + count("SwitchyardReceiptEntity"));
        assertEquals(0, count("SwitchyardDispatchEntity"), "the dead letter too");

        group(BLUE, EPOCH, "late", "user:u1");
        Pass late = CycleStore.clean(this::inTransaction, 100, 10);

        assertEquals(new Pass(1, 0, 0, 0, 0, false), late);
        assertEquals(0, count("SwitchyardObligationEntity") + count("SwitchyardDispatchEntity") + count("SwitchyardOwnerEntity"));
        CaptureRecord stored = inTransaction(em -> StateStore.read(em).orElseThrow());
        assertEquals(3L, stored.generation());
        assertEquals(GREEN, stored.destination(), "the sleeping destination stays");
    }

    @Test
    void withoutAStoredStateNothingIsKnownToHaveEnded() {
        group(BLUE, EPOCH, "o1", null);
        receipt(EPOCH, GREEN, "r1");

        assertEquals(new Pass(0, 0, 0, 0, 0, false), CycleStore.clean(this::inTransaction, 100, 10));

        assertEquals(1, count("SwitchyardObligationEntity"));
        assertEquals(1, count("SwitchyardReceiptEntity"));
    }

    private void decide(RoutingDecision decision, ClusterName self) {
        inTransaction(em -> StateStore.commit(em, decision, Site.COMMIT, self, NOW));
    }

    private String group(ClusterName source, String epoch, String obligationId, String ownerKey) {
        String id = UUID.randomUUID().toString();
        inTransaction(em -> {
            DispatchStore.record(em, source, epoch, id, List.of(new NewObligation(obligationId, REALM, "USER_UPSERT", ownerKey, null, "item", "header")),
                    NOW, NOW);
            return null;
        });
        return id;
    }

    private void cut(ClusterName source, String epoch, String obligationId) {
        inTransaction(em -> {
            SwitchyardCutEntity cut = new SwitchyardCutEntity();
            cut.setCutId(UUID.randomUUID().toString());
            cut.setSourceCluster(source);
            cut.setEpoch(epoch);
            cut.setState(CutState.OPEN);
            cut.setCreatedAt(NOW);
            em.persist(cut);
            SwitchyardCutMemberEntity member = new SwitchyardCutMemberEntity();
            member.setCutId(cut.getCutId());
            member.setObligationId(obligationId);
            em.persist(member);
            return null;
        });
    }

    private void receipt(String epoch, ClusterName source, String obligationId) {
        inTransaction(em -> {
            SwitchyardReceiptEntity receipt = new SwitchyardReceiptEntity();
            receipt.setEpoch(epoch);
            receipt.setSourceCluster(source);
            receipt.setRealmId(REALM);
            receipt.setObligationId(obligationId);
            em.persist(receipt);
            return null;
        });
    }

    private void receiptList(String epoch, ClusterName source, String obligationId, String attemptId, String listedObligationId) {
        inTransaction(em -> {
            SwitchyardReceiptListEntity list = new SwitchyardReceiptListEntity();
            list.setEpoch(epoch);
            list.setSourceCluster(source);
            list.setRealmId(REALM);
            list.setObligationId(obligationId);
            list.setAttemptId(attemptId);
            list.setListedObligationId(listedObligationId);
            em.persist(list);
            return null;
        });
    }

    private void listed(ClusterName holder, String epoch, String attemptId, String obligationId, String confirmedObligationId) {
        inTransaction(em -> {
            SwitchyardListedAttemptEntity listed = new SwitchyardListedAttemptEntity();
            listed.setEpoch(epoch);
            listed.setRealmId(REALM);
            listed.setAttemptId(attemptId);
            listed.setObligationId(obligationId);
            listed.setSourceCluster(holder);
            listed.setConfirmedObligationId(confirmedObligationId);
            listed.setOwnerKey("user:u1");
            em.persist(listed);
            return null;
        });
    }

    private void release(ClusterName source, String epoch, String obligationId) {
        inTransaction(em -> {
            SwitchyardReleaseEntity release = new SwitchyardReleaseEntity();
            release.setObligationId(obligationId);
            release.setSourceCluster(source);
            release.setEpoch(epoch);
            release.setRealmId(REALM);
            release.setRetiredAt(NOW);
            release.setDueAt(NOW);
            em.persist(release);
            return null;
        });
    }

    private Set<String> receipts() {
        return strings("SELECT CONCAT(r.epoch, ' ', CAST(r.sourceCluster AS String), ' ', r.realmId, ' ', r.obligationId) FROM SwitchyardReceiptEntity r");
    }

    private Set<String> obligations() {
        return strings("SELECT b.obligationId FROM SwitchyardObligationEntity b");
    }

    private Set<String> dispatches() {
        return strings("SELECT d.groupId FROM SwitchyardDispatchEntity d");
    }

    private Set<String> owners() {
        return strings("SELECT CONCAT(o.ownerKey, ' ', o.obligationId) FROM SwitchyardOwnerEntity o");
    }

    private Set<String> strings(String query) {
        return inTransaction(em -> em.createQuery(query, String.class).getResultStream().collect(Collectors.toCollection(TreeSet::new)));
    }

    private long count(String entity) {
        return inTransaction(em -> em.createQuery("SELECT COUNT(e) FROM " + entity + " e", Long.class).getSingleResult());
    }

    private <T> T inTransaction(Function<EntityManager, T> work) {
        try (EntityManager em = factory.createEntityManager()) {
            em.getTransaction().begin();
            T result = work.apply(em);
            em.getTransaction().commit();
            return result;
        }
    }
}
