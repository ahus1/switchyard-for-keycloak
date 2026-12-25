// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.UUID;
import java.util.function.Function;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceException;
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
import org.keycloak.switchyard.common.DecisionAnswer.Outcome;
import org.keycloak.switchyard.common.RoutingDecision;
import org.keycloak.switchyard.spi.store.StateStore.Result;
import org.keycloak.switchyard.spi.store.StateStore.Site;
import org.switchyardforkeycloak.spi.store.SwitchyardEpochGuardEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardStateEntity;

/** Commits and reads routing and capture decisions on the changelog's schema in H2 (R-CAP-1, R-CAP-27, R-CAP-30, R-PRX-157). */
class StateStoreTest {

    private static final ClusterName BLUE = ClusterName.BLUE;
    private static final ClusterName GREEN = ClusterName.GREEN;
    private static final String EPOCH = "11111111-1111-1111-1111-111111111111";
    private static final String OTHER_EPOCH = "22222222-2222-2222-2222-222222222222";
    private static final long NOW = 1_000_000;

    private Connection keepAlive;
    private SessionFactory factory;

    @BeforeEach
    void open() throws Exception {
        String url = "jdbc:h2:mem:state-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=200";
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
    void firstDecisionInitializesTheStateAndAnIdenticalRetryWritesNothing() {
        assertTrue(inTransaction(StateStore::read).isEmpty(), "a new database has no committed generation");

        Result first = commit(sleeping(1, BLUE), Site.COMMIT, BLUE, NOW);
        Result retry = commit(sleeping(1, BLUE), Site.COMMIT, BLUE, NOW + 5);

        assertEquals(Outcome.COMMITTED, first.outcome());
        assertEquals(Outcome.IDENTICAL, retry.outcome());
        CaptureRecord stored = inTransaction(StateStore::read).orElseThrow();
        assertEquals(new CaptureRecord(CaptureState.SLEEPING, NOW, CaptureRoute.PROXY, 1L, BLUE, null, null), stored);
        assertEquals(0, version(), "the retry did not write");
    }

    @Test
    void anOlderGenerationIsStaleAndTheSameGenerationWithOtherContentConflicts() {
        commit(sleeping(5, BLUE), Site.COMMIT, BLUE, NOW);

        assertEquals(Outcome.STALE, commit(sleeping(4, GREEN), Site.COMMIT, BLUE, NOW).outcome());
        assertEquals(Outcome.STALE, commit(recording(4, BLUE, EPOCH), Site.COMMIT, BLUE, NOW).outcome());
        Result conflict = commit(sleeping(5, GREEN), Site.COMMIT, BLUE, NOW);

        assertEquals(Outcome.CONFLICT, conflict.outcome());
        assertEquals(BLUE, conflict.state().destination());
        assertEquals(BLUE, inTransaction(StateStore::read).orElseThrow().destination());
    }

    @Test
    void wakeAdoptsANewEpochOnlyFromSleepingOnTheServingCluster() {
        commit(sleeping(1, BLUE), Site.COMMIT, BLUE, NOW);

        assertEquals(Outcome.CONFLICT, commit(recording(2, BLUE, EPOCH), Site.COMMIT, GREEN, NOW).outcome(),
                "a cluster that does not serve cannot start the cycle");
        Result wake = commit(recording(2, BLUE, EPOCH), Site.COMMIT, BLUE, NOW + 1);
        Result retry = commit(recording(2, BLUE, EPOCH), Site.COMMIT, BLUE, NOW + 2);
        Result otherCycle = commit(recording(3, BLUE, OTHER_EPOCH), Site.COMMIT, BLUE, NOW + 3);

        assertEquals(Outcome.COMMITTED, wake.outcome());
        assertEquals(CaptureState.RECORDING, wake.state().state());
        assertEquals(EPOCH, wake.state().recordingEpoch());
        assertEquals(BLUE, wake.state().activeSource());
        assertNull(wake.state().cloneMarker(), "a decision never marks the database ready to clone");
        assertEquals(NOW + 1, wake.state().storedAt());
        assertEquals(Outcome.IDENTICAL, retry.outcome());
        assertEquals(Outcome.CONFLICT, otherCycle.outcome(), "only sleep ends the running epoch");
        assertEquals(EPOCH, inTransaction(StateStore::read).orElseThrow().recordingEpoch());
    }

    @Test
    void aCopyNeverInstallsAnEpochOnAStandby() {
        Result copy = commit(recording(2, BLUE, EPOCH), Site.COPY, GREEN, NOW);
        Result retry = commit(recording(2, BLUE, EPOCH), Site.COPY, GREEN, NOW + 1);
        Result later = commit(new RoutingDecision(3, BLUE, CaptureState.RECORDING, CaptureRoute.DIRECT, EPOCH, null, null, null), Site.COPY, GREEN,
                NOW + 2);

        assertEquals(Outcome.COMMITTED, copy.outcome());
        assertEquals(Outcome.IDENTICAL, retry.outcome());
        assertEquals(Outcome.COMMITTED, later.outcome());
        CaptureRecord stored = inTransaction(StateStore::read).orElseThrow();
        assertEquals(CaptureState.SLEEPING, stored.state(), "yesterday's standby stays outside the cycle");
        assertNull(stored.recordingEpoch());
        assertNull(stored.activeSource());
        assertNull(stored.cloneMarker());
        assertEquals(3L, stored.generation());
        assertEquals(BLUE, stored.destination());
        assertEquals(CaptureRoute.DIRECT, stored.route());
    }

    @Test
    void aCloneKeepsItsInheritedMarkerAndRecordsTheDrainOfItsEpoch() {
        commit(recording(2, BLUE, EPOCH), Site.COMMIT, BLUE, NOW);
        mark("marker-1");

        RoutingDecision drain = new RoutingDecision(3, GREEN, CaptureState.RECORDING, CaptureRoute.PROXY, EPOCH, "DRAINING", BLUE, NOW + 60_000);
        Result copied = commit(drain, Site.COPY, GREEN, NOW + 1);

        assertEquals(Outcome.COMMITTED, copied.outcome());
        CaptureRecord stored = inTransaction(StateStore::read).orElseThrow();
        assertEquals(CaptureState.RECORDING, stored.state());
        assertEquals(EPOCH, stored.recordingEpoch());
        assertEquals(BLUE, stored.activeSource(), "the cycle's active source stays the cluster that committed the wake");
        assertEquals("marker-1", stored.cloneMarker());
        assertTrue(stored.cloneVerified());
        assertEquals(GREEN, stored.destination());
        assertEquals("DRAINING", stored.drainPhase());
        assertEquals(BLUE, stored.drainFrom());
        assertEquals(NOW + 60_000, stored.drainDeadline());
    }

    @Test
    void sleepEndsTheCycleAndKeepsTheDestination() {
        commit(recording(2, BLUE, EPOCH), Site.COMMIT, BLUE, NOW);
        mark("marker-1");
        commit(new RoutingDecision(3, GREEN, CaptureState.RECORDING, CaptureRoute.PROXY, EPOCH, null, null, null), Site.COMMIT, GREEN, NOW + 1);

        Result sleep = commit(sleeping(4, GREEN, EPOCH), Site.COMMIT, GREEN, NOW + 2);
        Result retry = commit(sleeping(4, GREEN, EPOCH), Site.COMMIT, GREEN, NOW + 3);
        Result wake = commit(recording(5, GREEN, OTHER_EPOCH), Site.COMMIT, GREEN, NOW + 3);

        assertEquals(Outcome.COMMITTED, sleep.outcome());
        assertEquals(new CaptureRecord(CaptureState.SLEEPING, NOW + 2, CaptureRoute.PROXY, 4L, GREEN, null, null), sleep.state());
        assertEquals(Outcome.IDENTICAL, retry.outcome());
        assertEquals(Outcome.COMMITTED, wake.outcome(), "a new cycle starts after sleep");
        assertEquals(GREEN, wake.state().activeSource());
        assertNull(wake.state().cloneMarker(), "the next cycle needs its own marker");
    }

    @Test
    void aSleepEndsOnlyTheEpochItNames() {
        commit(recording(2, BLUE, EPOCH), Site.COMMIT, BLUE, NOW);

        assertEquals(Outcome.CONFLICT, commit(sleeping(3, BLUE), Site.COMMIT, BLUE, NOW + 1).outcome(), "a sleep must name the cycle it ends");
        assertEquals(Outcome.STALE, commit(sleeping(3, BLUE, OTHER_EPOCH), Site.COMMIT, BLUE, NOW + 1).outcome());
        assertEquals(EPOCH, inTransaction(StateStore::read).orElseThrow().recordingEpoch());

        commit(sleeping(3, BLUE, EPOCH), Site.COMMIT, BLUE, NOW + 2);
        commit(recording(4, BLUE, OTHER_EPOCH), Site.COMMIT, BLUE, NOW + 3);
        Result delayed = commit(sleeping(9, BLUE, EPOCH), Site.COPY, BLUE, NOW + 4);

        assertEquals(Outcome.STALE, delayed.outcome(), "a delayed sleep for the ended cycle cannot end the next one, whatever its generation");
        assertEquals(OTHER_EPOCH, delayed.state().recordingEpoch());
        assertEquals(4L, delayed.state().generation());
    }

    @Test
    void aSleepForAnObsoleteEpochEndsItOnAReturningCluster() {
        commit(recording(2, BLUE, EPOCH), Site.COMMIT, BLUE, NOW);

        Result sleep = commit(sleeping(7, GREEN, EPOCH), Site.COPY, BLUE, NOW + 1);

        assertEquals(Outcome.COMMITTED, sleep.outcome());
        assertNull(sleep.state().recordingEpoch());
        assertEquals(GREEN, sleep.state().destination());
    }

    @Test
    void startingAndEndingAnEpochWaitsForEveryApplyHoldingAGuardStripe() {
        commit(sleeping(1, BLUE), Site.COMMIT, BLUE, NOW);
        try (EntityManager apply = factory.createEntityManager()) {
            apply.getTransaction().begin();
            apply.find(SwitchyardEpochGuardEntity.class, (short) 37, LockModeType.PESSIMISTIC_WRITE);

            assertThrows(PersistenceException.class, () -> commit(recording(2, BLUE, EPOCH), Site.COMMIT, BLUE, NOW + 1), "the wake waits");
            assertEquals(Outcome.COMMITTED, commit(sleeping(2, GREEN), Site.COMMIT, BLUE, NOW + 2).outcome(),
                    "a commit that keeps the epoch takes no stripe");
            apply.getTransaction().rollback();
        }
        assertEquals(Outcome.COMMITTED, commit(recording(3, GREEN, EPOCH), Site.COMMIT, GREEN, NOW + 3).outcome());
    }

    @Test
    void malformedDecisionsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> commit(recording(1, BLUE, null), Site.COMMIT, BLUE, NOW));
        assertThrows(IllegalArgumentException.class,
                () -> commit(new RoutingDecision(1, BLUE, CaptureState.SLEEPING, CaptureRoute.PROXY, EPOCH, null, null, null), Site.COMMIT, BLUE, NOW));
        assertThrows(IllegalArgumentException.class,
                () -> commit(new RoutingDecision(0, BLUE, CaptureState.SLEEPING, CaptureRoute.PROXY, null, null, null, null), Site.COMMIT, BLUE, NOW));
        assertThrows(IllegalArgumentException.class,
                () -> commit(new RoutingDecision(1, BLUE, CaptureState.RECORDING, CaptureRoute.PROXY, EPOCH, "DRAINING", null, NOW), Site.COMMIT, BLUE,
                        NOW));
        assertThrows(IllegalArgumentException.class,
                () -> commit(new RoutingDecision(1, BLUE, CaptureState.RECORDING, CaptureRoute.PROXY, EPOCH, null, null, null, OTHER_EPOCH), Site.COMMIT,
                        BLUE, NOW));
        assertTrue(inTransaction(StateStore::read).isEmpty());
    }

    @Test
    void readSeesACommitThatThePersistenceContextMissed() {
        commit(sleeping(1, BLUE), Site.COMMIT, BLUE, NOW);
        try (EntityManager em = factory.createEntityManager()) {
            em.getTransaction().begin();
            assertEquals(1L, StateStore.read(em).orElseThrow().generation());
            commit(sleeping(2, GREEN), Site.COMMIT, BLUE, NOW + 1);
            assertEquals(2L, StateStore.read(em).orElseThrow().generation());
            em.getTransaction().commit();
        }
        assertFalse(inTransaction(StateStore::read).isEmpty());
    }

    @Test
    void aFencedGenerationIsRefusedEvenBeforeTheFirstDecision() {
        assertTrue(inTransaction(em -> StateStore.fence(em, 2)).isEmpty(), "the fence reads that nothing is stored");

        assertEquals(Outcome.STALE, commit(recording(2, BLUE, EPOCH), Site.COMMIT, BLUE, NOW).outcome(), "a delayed commit of the fenced generation");
        assertEquals(Outcome.STALE, commit(sleeping(1, BLUE), Site.COPY, BLUE, NOW).outcome());
        assertTrue(inTransaction(StateStore::read).isEmpty());
        assertEquals(Outcome.COMMITTED, commit(sleeping(3, BLUE), Site.COMMIT, BLUE, NOW).outcome());
    }

    @Test
    void aFenceKeepsTheStoredDecisionAndOnlyEverRises() {
        commit(sleeping(1, BLUE), Site.COMMIT, BLUE, NOW);

        CaptureRecord read = inTransaction(em -> StateStore.fence(em, 2)).orElseThrow();
        inTransaction(em -> StateStore.fence(em, 1));

        assertEquals(1L, read.generation(), "the fence changes no decision");
        assertEquals(Outcome.STALE, commit(recording(2, BLUE, EPOCH), Site.COMMIT, BLUE, NOW).outcome(), "a lower fence does not lower it");
        assertEquals(CaptureState.SLEEPING, inTransaction(StateStore::read).orElseThrow().state());
        assertEquals(Outcome.COMMITTED, commit(recording(3, BLUE, EPOCH), Site.COMMIT, BLUE, NOW).outcome());
        assertThrows(IllegalArgumentException.class, () -> inTransaction(em -> StateStore.fence(em, 0)));
    }

    private static RoutingDecision sleeping(long generation, ClusterName destination) {
        return new RoutingDecision(generation, destination, CaptureState.SLEEPING, CaptureRoute.PROXY, null, null, null, null);
    }

    private static RoutingDecision sleeping(long generation, ClusterName destination, String endedEpoch) {
        return new RoutingDecision(generation, destination, CaptureState.SLEEPING, CaptureRoute.PROXY, null, null, null, null, endedEpoch);
    }

    private static RoutingDecision recording(long generation, ClusterName destination, String epoch) {
        return new RoutingDecision(generation, destination, CaptureState.RECORDING, CaptureRoute.PROXY, epoch, null, null, null);
    }

    private Result commit(RoutingDecision decision, Site site, ClusterName self, long now) {
        return inTransaction(em -> StateStore.commit(em, decision, site, self, now));
    }

    // stands in for the marker barrier of T-428
    private void mark(String marker) {
        inTransaction(em -> {
            SwitchyardStateEntity entity = em.find(SwitchyardStateEntity.class, SwitchyardStateEntity.SINGLETON);
            entity.setCloneMarker(marker);
            entity.setCloneMarkedAt(NOW);
            entity.setCloneVerified(true);
            return null;
        });
    }

    private long version() {
        return inTransaction(em -> em.find(SwitchyardStateEntity.class, SwitchyardStateEntity.SINGLETON).getVersion());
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
