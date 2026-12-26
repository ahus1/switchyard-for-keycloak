// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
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
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CutPage;
import org.keycloak.switchyard.common.CutPage.Blocker;
import org.keycloak.switchyard.common.CutTaken;
import org.keycloak.switchyard.common.RoutingDecision;
import org.keycloak.switchyard.spi.store.DispatchStore.NewObligation;
import org.keycloak.switchyard.spi.store.StateStore.Site;
import org.switchyardforkeycloak.spi.store.DispatchState;

/** Takes, checks and cleans fixed source cuts on the changelog's schema in H2; {@code SourceCutIT} races and times them on PostgreSQL. */
class SourceCutTest {

    private static final ClusterName SOURCE = ClusterName.BLUE;
    private static final String EPOCH = "epoch-1";
    private static final String QUEUE = "queue-1";
    private static final long NOW = 1_000_000;

    private Connection keepAlive;
    private SessionFactory factory;

    @BeforeEach
    void open() throws Exception {
        String url = "jdbc:h2:mem:cut-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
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
    void refusesACutUnlessTheSourceRecordsTheEpoch() {
        assertFalse(take("cut-0").taken());
        record(EPOCH);
        CutTaken other = take("cut-1", "epoch-0");
        assertFalse(other.taken());
        assertEquals(EPOCH, other.state().recordingEpoch());
        assertEquals(0L, (long) inTransaction(em -> em.createQuery("SELECT COUNT(c) FROM SwitchyardCutEntity c", Long.class).getSingleResult()));
    }

    @Test
    void refusesABacklogAboveTheLimitWithItsCountAndKeepsNoCut() {
        record(EPOCH);
        group("o-1", SOURCE, EPOCH);
        group("o-2", SOURCE, EPOCH);
        group("o-green", ClusterName.GREEN, EPOCH);

        CutTaken refused = inTransaction(em -> SourceCut.take(em, SOURCE, EPOCH, "cut-1", NOW, 1L));
        CutTaken taken = inTransaction(em -> SourceCut.take(em, SOURCE, EPOCH, "cut-2", NOW, 2L));

        assertFalse(refused.taken());
        assertEquals(CutTaken.Refusal.BACKLOG, refused.refusal());
        assertEquals(2L, refused.members());
        assertEquals(EPOCH, refused.state().recordingEpoch());
        assertFalse(page("cut-1", null, 10).open());
        assertTrue(taken.taken());
        assertEquals(2L, taken.members());
    }

    @Test
    void aBacklogThatGrewPastTheLimitAfterItsCountRemovesTheCutItTook() {
        record(EPOCH);
        group("o-1", SOURCE, EPOCH);
        group("o-2", SOURCE, EPOCH);

        CutTaken refused = inTransaction(em -> SourceCut.takeCounted(em, SOURCE, EPOCH, "cut-1", NOW, 1L));

        assertEquals(CutTaken.Refusal.BACKLOG, refused.refusal());
        assertEquals(2L, refused.members());
        assertEquals(0L, (long) inTransaction(em -> em.createQuery("SELECT COUNT(m) FROM SwitchyardCutMemberEntity m", Long.class).getSingleResult()));
        assertEquals(0L, (long) inTransaction(em -> em.createQuery("SELECT COUNT(c) FROM SwitchyardCutEntity c", Long.class).getSingleResult()));
    }

    @Test
    void holdsTheSourcesOutstandingObligationsOfTheEpochAndNothingCommittedLater() {
        record(EPOCH);
        String a = group("o-a", SOURCE, EPOCH);
        String b = group("o-b", SOURCE, EPOCH);
        group("o-old", SOURCE, "epoch-0");
        group("o-green", ClusterName.GREEN, EPOCH);

        CutTaken cut = take("cut-1");
        group("o-late", SOURCE, EPOCH);

        assertEquals(2L, cut.members());
        assertEquals(Set.of("o-a", "o-b"), Set.copyOf(ids(page("cut-1", null, 10))));
        assertEquals(Set.of(a, b), page("cut-1", null, 10).blockers().stream().map(Blocker::groupId).collect(Collectors.toSet()));
    }

    @Test
    void anObligationUncommittedWhenTheCutIsTakenNeverJoinsIt() {
        record(EPOCH);
        group("o-a", SOURCE, EPOCH);
        try (EntityManager open = factory.createEntityManager()) {
            open.getTransaction().begin();
            DispatchStore.record(open, SOURCE, EPOCH, UUID.randomUUID().toString(), List.of(obligation("o-open")), NOW, NOW);
            open.flush();

            assertEquals(1L, take("cut-1").members());
            open.getTransaction().commit();
        }
        assertEquals(List.of("o-a"), ids(page("cut-1", null, 10)));
    }

    @Test
    void onlyAGroupAcceptedByThePinnedQueueStopsBlocking() {
        record(EPOCH);
        String pinned = group("o-1", SOURCE, EPOCH);
        String other = group("o-2", SOURCE, EPOCH);
        String dead = group("o-3", SOURCE, EPOCH);
        String flight = group("o-4", SOURCE, EPOCH);
        String reserved = group("o-5", SOURCE, EPOCH);
        set(pinned, DispatchState.QUEUED, "a-1", QUEUE, null);
        set(other, DispatchState.QUEUED, "a-2", "queue-0", null);
        set(dead, DispatchState.DEAD_LETTER, "a-3", null, "refused");
        set(flight, DispatchState.IN_FLIGHT, "a-4", null, null);
        set(reserved, DispatchState.RESERVED, "a-5", null, null);
        take("cut-1");

        List<Blocker> blockers = page("cut-1", null, 10).blockers();

        assertEquals(Set.of(new Blocker("o-2", other, "realm", CutPage.State.QUEUED, "a-2", "queue-0", null),
                new Blocker("o-3", dead, "realm", CutPage.State.DEAD_LETTER, "a-3", null, "refused"),
                new Blocker("o-4", flight, "realm", CutPage.State.IN_FLIGHT, "a-4", null, null),
                new Blocker("o-5", reserved, "realm", CutPage.State.RESERVED, "a-5", null, null)), Set.copyOf(blockers));
        assertEquals(blockers.stream().map(Blocker::groupId).sorted().toList(), blockers.stream().map(Blocker::groupId).toList());
    }

    @Test
    void withoutAnIncarnationEveryQueuedGroupBlocksAndAParkedGroupAlwaysBlocks() {
        record(EPOCH);
        String accepted = group("o-1", SOURCE, EPOCH);
        String parked = group("o-2", SOURCE, EPOCH);
        set(accepted, DispatchState.QUEUED, "a-1", QUEUE, null);
        set(parked, DispatchState.PARKED, "a-2", QUEUE, null);
        take("cut-1");

        assertEquals(Set.of(new Blocker("o-1", accepted, "realm", CutPage.State.QUEUED, "a-1", QUEUE, null),
                new Blocker("o-2", parked, "realm", CutPage.State.PARKED, "a-2", null, null)),
                Set.copyOf(inTransaction(em -> SourceCut.page(em, "cut-1", null, null, 10)).blockers()),
                "R-PRX-156: the cluster that is not serving counts an update only once applied or superseded");
        assertEquals(List.of("o-2"), ids(page("cut-1", null, 10)), "a parked group blocks even against the pinned queue");
    }

    @Test
    void aRetiredMemberStopsBlockingAndAnEmptyOpenCutIsClear() {
        record(EPOCH);
        String a = group("o-a", SOURCE, EPOCH);
        take("cut-1");
        set(a, DispatchState.IN_FLIGHT, "a-1", null, null);
        assertEquals(1, count(em -> DispatchStore.retired(em, "a-1", List.of(a), NOW).groups()));

        CutPage page = page("cut-1", null, 10);

        assertTrue(page.open());
        assertEquals(List.of(), page.blockers());
        assertNull(page.next());
    }

    @Test
    void pagesTheBlockersByGroup() {
        record(EPOCH);
        Map<String, String> obligations = new TreeMap<>();
        for (String id : List.of("o-3", "o-1", "o-5", "o-2", "o-4")) {
            obligations.put(group(id, SOURCE, EPOCH), id);
        }
        take("cut-1");
        List<String> inGroupOrder = List.copyOf(obligations.values());

        CutPage first = page("cut-1", null, 2);
        CutPage second = page("cut-1", first.next(), 2);
        CutPage last = page("cut-1", second.next(), 2);

        assertEquals(inGroupOrder.subList(0, 2), ids(first));
        assertEquals(inGroupOrder.subList(2, 4), ids(second));
        assertEquals(inGroupOrder.subList(4, 5), ids(last));
        assertNull(last.next());
    }

    @Test
    void aBlockingGroupWrittenAfterTheCutHoldsNoMemberYetThePagesContinuePastIt() {
        record(EPOCH);
        group("o-member", SOURCE, EPOCH, "g-2");
        take("cut-1");
        group("o-late", SOURCE, EPOCH, "g-1");

        CutPage first = page("cut-1", null, 1);
        CutPage second = page("cut-1", first.next(), 1);

        assertTrue(first.open());
        assertEquals(List.of(), first.blockers());
        assertEquals("g-1", first.next());
        assertEquals(List.of("o-member"), ids(second));
        assertNull(second.next());
    }

    @Test
    void anAdministrativeRemovalInvalidatesTheOpenCutsOfTheSource() {
        record(EPOCH);
        group("o-a", SOURCE, EPOCH);
        group("o-b", SOURCE, EPOCH);
        take("cut-1");
        assertEquals(0, count(em -> DispatchStore.remove(em, SOURCE, EPOCH, "realm", List.of("o-missing"), NOW)));
        assertTrue(page("cut-1", null, 10).open());

        assertEquals(1, count(em -> DispatchStore.remove(em, SOURCE, EPOCH, "realm", List.of("o-a"), NOW)));

        CutPage page = page("cut-1", null, 10);
        assertFalse(page.open());
        assertEquals(List.of(), page.blockers());
        assertFalse(test(em -> SourceCut.complete(em, "cut-1")));
    }

    @Test
    void completesOrInvalidatesAnOpenCutOnceAndAnUnknownCutIsClosed() {
        record(EPOCH);
        group("o-a", SOURCE, EPOCH);
        take("cut-1");
        take("cut-2");

        assertTrue(test(em -> SourceCut.complete(em, "cut-1")));
        assertFalse(test(em -> SourceCut.invalidate(em, "cut-1")));
        assertTrue(test(em -> SourceCut.invalidate(em, "cut-2")));
        assertFalse(page("cut-1", null, 10).open());
        assertFalse(page("cut-2", null, 10).open());
        assertFalse(page("cut-9", null, 10).open());
    }

    @Test
    void cleansClosedAndExpiredCutsInBoundedPassesAndKeepsLiveOnes() {
        record(EPOCH);
        for (String id : List.of("o-1", "o-2", "o-3")) {
            group(id, SOURCE, EPOCH);
        }
        take("cut-done", NOW);
        take("cut-old", NOW - 10);
        take("cut-live", NOW);
        inTransaction(em -> SourceCut.complete(em, "cut-done"));

        SourceCut.Pass first = inTransaction(em -> SourceCut.clean(em, NOW - 5, 4));
        assertEquals(new SourceCut.Pass(4, 1, true), first);
        SourceCut.Pass second = inTransaction(em -> SourceCut.clean(em, NOW - 5, 4));
        assertEquals(new SourceCut.Pass(2, 1, false), second);
        assertEquals(new SourceCut.Pass(0, 0, false), inTransaction(em -> SourceCut.clean(em, NOW - 5, 4)));

        assertFalse(page("cut-old", null, 10).open());
        assertEquals(Set.of("o-1", "o-2", "o-3"), Set.copyOf(ids(page("cut-live", null, 10))));
    }

    private void record(String epoch) {
        inTransaction(em -> StateStore.commit(em, new RoutingDecision(1, SOURCE, CaptureState.RECORDING, CaptureRoute.PROXY, epoch, null, null, null),
                Site.COMMIT, SOURCE, NOW));
    }

    private CutTaken take(String cutId) {
        return take(cutId, EPOCH);
    }

    private CutTaken take(String cutId, String epoch) {
        return inTransaction(em -> SourceCut.take(em, SOURCE, epoch, cutId, NOW));
    }

    private CutTaken take(String cutId, long now) {
        return inTransaction(em -> SourceCut.take(em, SOURCE, EPOCH, cutId, now));
    }

    private CutPage page(String cutId, String after, int limit) {
        return inTransaction(em -> SourceCut.page(em, cutId, QUEUE, after, limit));
    }

    private String group(String obligationId, ClusterName source, String epoch) {
        return group(obligationId, source, epoch, UUID.randomUUID().toString());
    }

    private String group(String obligationId, ClusterName source, String epoch, String id) {
        inTransaction(em -> {
            DispatchStore.record(em, source, epoch, id, List.of(obligation(obligationId)), NOW, NOW);
            return null;
        });
        return id;
    }

    private void set(String groupId, DispatchState state, String attemptId, String incarnation, String reason) {
        inTransaction(em -> em.createQuery("UPDATE SwitchyardDispatchEntity d SET d.state = :state, d.attemptId = :attempt,"
                + " d.incarnation = :incarnation, d.reason = :reason WHERE d.groupId = :group")
                .setParameter("state", state)
                .setParameter("attempt", attemptId)
                .setParameter("incarnation", incarnation)
                .setParameter("reason", reason)
                .setParameter("group", groupId)
                .executeUpdate());
    }

    private static NewObligation obligation(String id) {
        return new NewObligation(id, "realm", "USER_UPSERT", "user:" + id, null, null, null);
    }

    private static List<String> ids(CutPage page) {
        return page.blockers().stream().map(Blocker::obligationId).toList();
    }

    private int count(Function<EntityManager, Integer> work) {
        return inTransaction(work);
    }

    private boolean test(Function<EntityManager, Boolean> work) {
        return inTransaction(work);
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
