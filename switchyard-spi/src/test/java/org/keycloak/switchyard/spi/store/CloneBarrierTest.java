// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.CloneBarrierAnswer;
import org.keycloak.switchyard.common.CloneBarrierAnswer.Phase;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.RoutingDecision;
import org.keycloak.switchyard.spi.store.StateStore.Site;
import org.switchyardforkeycloak.spi.store.SwitchyardStateEntity;

/** The clone barrier and the conditional marker on the changelog's schema in H2, with PostgreSQL's functions faked (R-CAP-26, R-CAP-27, A-102). */
class CloneBarrierTest {

    private static final ClusterName BLUE = ClusterName.BLUE;
    private static final ClusterName GREEN = ClusterName.GREEN;
    private static final String EPOCH = "11111111-1111-1111-1111-111111111111";
    private static final String MARKER = "33333333-3333-3333-3333-333333333333";
    private static final long NOW = 1_000_000;

    private Connection keepAlive;
    private SessionFactory factory;
    private final FakeDatabase db = new FakeDatabase();

    private static final class FakeDatabase implements CloneBarrier.Database {
        boolean verifiable = true;
        boolean blocked = true;
        int samples;
        String checked;

        @Override
        public boolean verifiable() {
            return verifiable;
        }

        @Override
        public String currentTransactionId() {
            samples++;
            return String.valueOf(100 * samples);
        }

        @Override
        public boolean passed(String sample) {
            checked = sample;
            return !blocked;
        }

        @Override
        public Long oldestMillis(long since) {
            return 4_000L;
        }
    }

    @BeforeEach
    void open() throws Exception {
        String url = "jdbc:h2:mem:barrier-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=200";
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

    // A-102: a restart or a repeated poll resumes the barrier rather than moving it
    @Test
    void theSampleIsTakenOnceForTheEpoch() {
        wake(1, EPOCH);
        CloneBarrierAnswer first = sample(BLUE, NOW);
        CloneBarrierAnswer again = sample(BLUE, NOW + 5_000);
        assertEquals(Phase.WAITING, first.phase());
        assertEquals(NOW, again.sampledAt());
        assertEquals(1, db.samples);
        assertEquals("100", stored().getCloneBarrierSample());
    }

    // R-CAP-26: a transaction older than the sample blocks the marker until it ends; nothing is written while it waits
    @Test
    void theMarkerWaitsForTheBarrierAndIsStoredVerifiedOnce() {
        wake(1, EPOCH);
        sample(BLUE, NOW);
        CloneBarrierAnswer waiting = check(BLUE);
        assertEquals(Phase.WAITING, waiting.phase());
        assertEquals(4_000L, waiting.oldestMillis());
        assertEquals("100", db.checked);
        assertEquals(Phase.WAITING, mark(MARKER, BLUE).phase());
        assertNull(stored().getCloneMarker(), "nothing is written while the barrier waits");

        db.blocked = false;
        assertEquals(Phase.OPEN, check(BLUE).phase());
        CloneBarrierAnswer marked = mark(MARKER, BLUE);
        assertEquals(Phase.OPEN, marked.phase());
        assertEquals(MARKER, marked.state().cloneMarker());
        assertEquals(Boolean.TRUE, marked.state().cloneVerified());
        assertEquals(Phase.OPEN, mark(MARKER, BLUE).phase(), "a retry with the same marker succeeds");
        assertEquals(Phase.REFUSED, mark("44444444-4444-4444-4444-444444444444", BLUE).phase(), "another marker never replaces it");
        assertEquals(Phase.OPEN, sample(BLUE, NOW + 9_000).phase(), "a poll after the marker answers it");
    }

    @Test
    void aMarkBeforeAnySampleWritesNothing() {
        wake(1, EPOCH);
        db.blocked = false;
        assertEquals(Phase.WAITING, mark(MARKER, BLUE).phase());
        assertNull(stored().getCloneMarker());
    }

    // R-DOC-66: other databases store the marker unverified, without a sample
    @Test
    void otherDatabasesStoreTheMarkerUnverified() {
        db.verifiable = false;
        wake(1, EPOCH);
        assertEquals(Phase.UNVERIFIED, sample(BLUE, NOW).phase());
        assertEquals(0, db.samples);
        CloneBarrierAnswer marked = mark(MARKER, BLUE);
        assertEquals(Phase.UNVERIFIED, marked.phase());
        assertEquals(Boolean.FALSE, marked.state().cloneVerified());
    }

    // R-CAP-27: only the epoch's active source stores a marker; a standby, a sleeping cluster or another epoch never does
    @Test
    void onlyTheActiveSourceOfTheEpochStoresAMarker() {
        assertEquals(Phase.REFUSED, sample(BLUE, NOW).phase(), "no state");
        wake(1, EPOCH);
        db.blocked = false;
        sample(BLUE, NOW);
        assertEquals(Phase.REFUSED, sample(GREEN, NOW).phase(), "a clone of the active database names the original source");
        assertEquals(Phase.REFUSED, mark(MARKER, GREEN).phase());
        assertEquals(Phase.REFUSED, inTransaction(em -> CloneBarrier.mark(em, db, "22222222-2222-2222-2222-222222222222", MARKER, BLUE, NOW)).phase());
        assertNull(stored().getCloneMarker());
        assertThrows(IllegalArgumentException.class, () -> mark(" ", BLUE));
    }

    // R-CAP-28: sleep clears the marker and the sample, so the next wake samples afresh; a routing decision within the epoch keeps them
    @Test
    void aRoutingDecisionKeepsTheMarkerAndSleepClearsIt() {
        wake(1, EPOCH);
        db.blocked = false;
        sample(BLUE, NOW);
        mark(MARKER, BLUE);
        inTransaction(em -> StateStore.commit(em, new RoutingDecision(2, GREEN, CaptureState.RECORDING, CaptureRoute.PROXY, EPOCH, "DRAINING", BLUE,
                NOW + 60_000), Site.COMMIT, BLUE, NOW));
        assertEquals(MARKER, stored().getCloneMarker());
        assertEquals("100", stored().getCloneBarrierSample());

        inTransaction(em -> StateStore.commit(em, new RoutingDecision(3, GREEN, CaptureState.SLEEPING, CaptureRoute.PROXY, null, null, null, null, EPOCH),
                Site.COMMIT, BLUE, NOW));
        assertNull(stored().getCloneMarker());
        assertNull(stored().getCloneBarrierSample());
        assertNull(stored().getCloneBarrierAt());

        wake(4, "55555555-5555-5555-5555-555555555555");
        inTransaction(em -> CloneBarrier.sample(em, db, "55555555-5555-5555-5555-555555555555", BLUE, NOW + 1));
        assertEquals("200", stored().getCloneBarrierSample());
        assertEquals(2, db.samples);
    }

    private void wake(long generation, String epoch) {
        inTransaction(em -> StateStore.commit(em, new RoutingDecision(generation, BLUE, CaptureState.RECORDING, CaptureRoute.PROXY, epoch, null, null, null),
                Site.COMMIT, BLUE, NOW));
    }

    private CloneBarrierAnswer sample(ClusterName self, long now) {
        return inTransaction(em -> CloneBarrier.sample(em, db, EPOCH, self, now));
    }

    private CloneBarrierAnswer check(ClusterName self) {
        return inTransaction(em -> CloneBarrier.check(em, db, EPOCH, self));
    }

    private CloneBarrierAnswer mark(String marker, ClusterName self) {
        return inTransaction(em -> CloneBarrier.mark(em, db, EPOCH, marker, self, NOW));
    }

    private SwitchyardStateEntity stored() {
        return inTransaction(em -> em.find(SwitchyardStateEntity.class, SwitchyardStateEntity.SINGLETON));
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
