// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.UUID;
import java.util.function.Function;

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
import org.keycloak.switchyard.common.DecisionAnswer.Outcome;
import org.keycloak.switchyard.common.RoutingDecision;
import org.keycloak.switchyard.spi.store.StateStore.Site;

/** The serving cluster is the stored decision's destination for each kind of decision, at its commit site and as a copy (D-386). */
class ServingTest {

    private static final ClusterName BLUE = ClusterName.BLUE;
    private static final ClusterName GREEN = ClusterName.GREEN;
    private static final String EPOCH = "11111111-1111-1111-1111-111111111111";
    private static final long NOW = 1_000_000;

    private Connection keepAlive;
    private SessionFactory factory;

    @BeforeEach
    void open() throws Exception {
        String url = "jdbc:h2:mem:serving-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=200";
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
    void theServingClusterFollowsEveryKindOfDecisionOnTheCluster() {
        assertNull(Serving.of(inTransaction(StateStore::read).orElse(null)), "no decision, no serving cluster");

        assertServing(BLUE, sleeping(1, BLUE, null), Site.COMMIT);
        assertServing(BLUE, recording(2, BLUE, null, null), Site.COMMIT);
        // the drain commits on its target and is copied here; the target serves while the source drains
        assertServing(GREEN, recording(3, GREEN, "DRAINING", BLUE), Site.COPY);
        // a cancel commits on the return cluster
        assertServing(BLUE, recording(4, BLUE, null, null), Site.COMMIT);
        assertServing(GREEN, recording(5, GREEN, "DRAINING", BLUE), Site.COPY);
        assertServing(GREEN, recording(6, GREEN, null, null), Site.COPY);
        assertServing(GREEN, sleeping(7, GREEN, EPOCH), Site.COPY);
    }

    @Test
    void aStandbyThatOnlyReceivesCopiesNamesTheSameServingCluster() {
        assertServing(BLUE, sleeping(1, BLUE, null), Site.COPY);
        assertServing(BLUE, recording(2, BLUE, null, null), Site.COPY);
        assertServing(GREEN, sleeping(3, GREEN, null), Site.COPY);
    }

    private void assertServing(ClusterName expected, RoutingDecision decision, Site site) {
        ClusterName self = site == Site.COMMIT ? decision.destination() : BLUE;
        StateStore.Result result = inTransaction(em -> StateStore.commit(em, decision, site, self, NOW + decision.generation()));
        assertEquals(Outcome.COMMITTED, result.outcome(), decision.toString());
        CaptureRecord stored = inTransaction(StateStore::read).orElseThrow();
        assertEquals(expected, Serving.of(stored), decision.toString());
        assertTrue(Serving.serves(stored, expected));
        assertFalse(Serving.serves(stored, expected.peer()));
    }

    private static RoutingDecision sleeping(long generation, ClusterName destination, String endedEpoch) {
        return new RoutingDecision(generation, destination, CaptureState.SLEEPING, CaptureRoute.PROXY, null, null, null, null, endedEpoch);
    }

    private static RoutingDecision recording(long generation, ClusterName destination, String drainPhase, ClusterName drainFrom) {
        return new RoutingDecision(generation, destination, CaptureState.RECORDING, CaptureRoute.PROXY, EPOCH, drainPhase, drainFrom,
                drainPhase == null ? null : NOW + 60_000);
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
