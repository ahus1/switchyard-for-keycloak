// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.stream.IntStream;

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
import org.keycloak.switchyard.common.Release;
import org.keycloak.switchyard.spi.capture.Releases;
import org.keycloak.switchyard.spi.store.DispatchStore.Claim;
import org.keycloak.switchyard.spi.store.DispatchStore.NewObligation;
import org.switchyardforkeycloak.spi.store.SwitchyardListedAttemptEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardReceiptEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardReceiptListEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardReleaseEntity;

/**
 * Releases of retired obligations on the changelog's schema in H2 (R-SPI-125, R-APL-44): which retirements insert release rows and when they
 * come due, which rows a claim takes, what a release deletes on the target, and the node's loop of releases; {@code ReleaseIT} races the claim
 * on PostgreSQL.
 */
class ReleaseTest {

    private static final ClusterName SOURCE = ClusterName.BLUE;
    private static final String EPOCH = "epoch-1";
    private static final long NOW = 1_000_000;
    private static final long FENCE = NOW + 5_000;
    private static final long HOLD = 5_000;

    private Connection keepAlive;
    private SessionFactory factory;

    @BeforeEach
    void open() throws Exception {
        String url = "jdbc:h2:mem:release-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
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
    void everyRetirementReleasesItsObligationsNoEarlierThanTheRetryFence() {
        NewObligation confirmed = obligation("user:u1");
        String group = group(List.of(confirmed));
        Claim claim = inTransaction(em -> DispatchStore.claim(em, group, SOURCE, EPOCH, NOW, FENCE, CaptureRoute.DIRECT, null, 16)).claim();

        assertEquals(Boolean.TRUE, inTransaction(em -> DispatchStore.retire(em, group, claim.attemptId(), NOW)));
        SwitchyardReleaseEntity release = inTransaction(em -> em.find(SwitchyardReleaseEntity.class, confirmed.obligationId()));
        assertEquals(NOW, release.getRetiredAt());
        assertEquals(FENCE, release.getDueAt(), "a copy of the attempt may still be applied until its fence");
        assertEquals(SOURCE, release.getSourceCluster());
        assertEquals("realm", release.getRealmId());

        NewObligation removed = obligation("user:u2");
        group(List.of(removed));
        assertEquals(1, (int) inTransaction(em -> DispatchStore.remove(em, SOURCE, EPOCH, "realm", List.of(removed.obligationId()), NOW)));
        assertEquals(NOW, inTransaction(em -> em.find(SwitchyardReleaseEntity.class, removed.obligationId())).getDueAt(),
                "an administrator's removal releases as a retirement does");
    }

    @Test
    void aGroupThatNeverReleasesRetiresWithoutReleaseRows() {
        NewObligation singleUse = obligation("single-use:k1");
        String group = group(List.of(singleUse));
        Claim claim = inTransaction(em -> DispatchStore.claim(em, group, SOURCE, EPOCH, NOW, FENCE, CaptureRoute.DIRECT, null, 16)).claim();
        inTransaction(em -> DispatchStore.noRelease(em, List.of(group)));

        assertEquals(1, inTransaction(em -> DispatchStore.retired(em, claim.attemptId(), List.of(group), NOW)).groups());
        assertEquals(0L, releaseRows());
    }

    @Test
    void aClaimTakesTheDueRowsOfTheRealmThatNoListNamesAndHoldsThemBack() {
        String due = released("realm", NOW);
        String later = released("realm", NOW + 1);
        String elsewhere = released("other", NOW);
        String listed = released("realm", NOW);
        released(ClusterName.GREEN, "realm", NOW);
        inTransaction(em -> {
            SwitchyardReceiptListEntity list = new SwitchyardReceiptListEntity();
            list.setEpoch(EPOCH);
            list.setSourceCluster(ClusterName.GREEN);
            list.setRealmId("realm");
            list.setObligationId(UUID.randomUUID().toString());
            list.setAttemptId(UUID.randomUUID().toString());
            list.setListedObligationId(listed);
            em.persist(list);
            return null;
        });

        assertEquals(List.of("other", "realm"), inTransaction(em -> ReleaseStore.dueRealms(em, SOURCE, EPOCH, NOW)));
        assertEquals(List.of(due), claim("realm", NOW, 100));
        assertEquals(NOW + HOLD, inTransaction(em -> em.find(SwitchyardReleaseEntity.class, due)).getDueAt());
        assertEquals(List.of(), claim("realm", NOW, 100), "another node finds the claimed row held back");
        assertEquals(List.of(later), claim("realm", NOW + 1, 100));
        assertEquals(List.of(elsewhere), claim("other", NOW, 100));
        assertEquals(List.of(due), claim("realm", NOW + HOLD, 100), "a node that died after its claim leaves rows due after the hold");
    }

    @Test
    void aClaimTakesAtMostTheLimitInTheOrderTheyCameDue() {
        List<String> ids = IntStream.range(0, 5).mapToObj(i -> released("realm", NOW - i)).toList();

        assertEquals(List.of(ids.get(3), ids.get(4)).stream().sorted().toList(), claim("realm", NOW, 2));
    }

    @Test
    void anAcknowledgementDeletesTheRowsAndAFailureMakesThemDueAgain() {
        String acknowledged = released("realm", NOW);
        String failed = released("realm", NOW);

        assertEquals(1, (int) inTransaction(em -> ReleaseStore.acknowledged(em, List.of(acknowledged))));
        assertEquals(1, (int) inTransaction(em -> ReleaseStore.failed(em, List.of(failed), NOW + 100)));
        assertNull(inTransaction(em -> em.find(SwitchyardReleaseEntity.class, acknowledged)));
        assertEquals(NOW + 100, inTransaction(em -> em.find(SwitchyardReleaseEntity.class, failed)).getDueAt());
    }

    @Test
    void aReleaseDeletesTheReceiptsTheirListsAndTheStoredListsNamingTheObligations() {
        // this cluster is GREEN, the target of BLUE's releases
        ClusterName holder = ClusterName.GREEN;
        String released = UUID.randomUUID().toString();
        String kept = UUID.randomUUID().toString();
        inTransaction(em -> {
            for (String id : List.of(released, kept)) {
                receipt(em, EPOCH, id);
                receiptList(em, id);
                listedAttempt(em, holder, id);
            }
            receipt(em, "epoch-0", released);
            listedAttempt(em, SOURCE, released);
            return null;
        });

        ReleaseStore.Released result = inTransaction(em -> ReleaseStore.release(em, holder, SOURCE, EPOCH, "realm", List.of(released,
                UUID.randomUUID().toString())));

        assertEquals(new ReleaseStore.Released(1, 1, 1), result, "an obligation without a receipt is skipped");
        assertEquals(Map.of("SwitchyardReceiptEntity", 2L, "SwitchyardReceiptListEntity", 1L, "SwitchyardListedAttemptEntity", 2L), Map.of(
                "SwitchyardReceiptEntity", rows("SwitchyardReceiptEntity"), "SwitchyardReceiptListEntity", rows("SwitchyardReceiptListEntity"),
                "SwitchyardListedAttemptEntity", rows("SwitchyardListedAttemptEntity")), "another epoch's receipt and another holder's list stay");
    }

    @Test
    void theLoopSendsFullReleasesBackToBackAndStopsAtTheFirstFailure() {
        for (int i = 0; i < Release.MAX_OBLIGATIONS * 2 + 1; i++) {
            released("realm", NOW);
        }
        released("other", NOW);
        List<Release> sent = new ArrayList<>();
        AtomicLong clock = new AtomicLong(NOW);
        Releases releases = releases(clock, release -> {
            sent.add(release);
            return null;
        });

        assertEquals(Release.MAX_OBLIGATIONS * 2 + 2, releases.run());
        assertEquals(List.of(1, 100, 100, 1), sent.stream().map(release -> release.obligationIds().size()).toList());
        assertEquals(List.of("other", "realm", "realm", "realm"), sent.stream().map(Release::realm).toList());
        assertTrue(sent.stream().allMatch(release -> release.source() == SOURCE && EPOCH.equals(release.recordingEpoch())));
        assertEquals(0L, releaseRows());

        String failing = released("realm", NOW);
        released("realm", NOW);
        List<Release> refused = new ArrayList<>();
        Releases failingReleases = releases(clock, release -> {
            refused.add(release);
            return "the other cluster is not ready";
        });
        assertEquals(0, failingReleases.run());
        assertEquals(1, refused.size(), "a failure ends the run");
        assertEquals(NOW + 100, inTransaction(em -> em.find(SwitchyardReleaseEntity.class, failing)).getDueAt(), "due again after the backoff");
        clock.addAndGet(1_000);
        assertEquals(0, failingReleases.run());
        assertEquals(NOW + 1_000 + 1_000, inTransaction(em -> em.find(SwitchyardReleaseEntity.class, failing)).getDueAt(),
                "the backoff grows while the releases keep failing");
    }

    @Test
    void theLoopClaimsAndSendsNothingWhileTheOtherClusterIsNotReady() {
        released("realm", NOW);
        List<Release> sent = new ArrayList<>();

        assertEquals(0, releases(new AtomicLong(NOW), release -> {
            sent.add(release);
            return null;
        }, false).run());
        assertEquals(List.of(), sent);
        assertEquals(1, releases(new AtomicLong(NOW), release -> {
            sent.add(release);
            return null;
        }).run());
    }

    @Test
    void theLoopSendsNothingWhileTheNodeDoesNotRecord() {
        released("realm", NOW);
        List<Release> sent = new ArrayList<>();
        Releases releases = new Releases(SOURCE, () -> new CaptureRecord(CaptureState.SLEEPING, 0L, CaptureRoute.DIRECT, 1L, ClusterName.GREEN, null, null), store(), (route, release) -> {
            sent.add(release);
            return null;
        }, () -> NOW, HOLD, route -> true);

        assertEquals(0, releases.run());
        assertEquals(List.of(), sent);
    }

    private Releases releases(AtomicLong clock, Function<Release, String> sender) {
        return releases(clock, sender, true);
    }

    private Releases releases(AtomicLong clock, Function<Release, String> sender, boolean ready) {
        return new Releases(SOURCE, () -> new CaptureRecord(CaptureState.RECORDING, 0L, CaptureRoute.DIRECT, 1L, ClusterName.GREEN, EPOCH, null), store(),
                (route, release) -> sender.apply(release), clock::get, HOLD, route -> ready);
    }

    private Releases.Store store() {
        return new Releases.Store() {
            @Override
            public List<String> dueRealms(String epoch, long now) {
                return inTransaction(em -> ReleaseStore.dueRealms(em, SOURCE, epoch, now));
            }

            @Override
            public Releases.Claimed claim(String epoch, String realmId, long now, long holdUntil, int limit) {
                return new Releases.Claimed(realmId, inTransaction(em -> ReleaseStore.claim(em, SOURCE, epoch, realmId, now, holdUntil, limit)));
            }

            @Override
            public void acknowledged(List<String> obligationIds) {
                inTransaction(em -> ReleaseStore.acknowledged(em, obligationIds));
            }

            @Override
            public void failed(List<String> obligationIds, long dueAt) {
                inTransaction(em -> ReleaseStore.failed(em, obligationIds, dueAt));
            }
        };
    }

    private List<String> claim(String realmId, long now, int limit) {
        return inTransaction(em -> ReleaseStore.claim(em, SOURCE, EPOCH, realmId, now, now + HOLD, limit));
    }

    private String released(String realmId, long dueAt) {
        return released(SOURCE, realmId, dueAt);
    }

    private String released(ClusterName source, String realmId, long dueAt) {
        String id = UUID.randomUUID().toString();
        inTransaction(em -> {
            SwitchyardReleaseEntity row = new SwitchyardReleaseEntity();
            row.setObligationId(id);
            row.setSourceCluster(source);
            row.setEpoch(EPOCH);
            row.setRealmId(realmId);
            row.setRetiredAt(dueAt);
            row.setDueAt(dueAt);
            em.persist(row);
            return null;
        });
        return id;
    }

    private static void receipt(EntityManager em, String epoch, String obligationId) {
        SwitchyardReceiptEntity receipt = new SwitchyardReceiptEntity();
        receipt.setEpoch(epoch);
        receipt.setSourceCluster(SOURCE);
        receipt.setRealmId("realm");
        receipt.setObligationId(obligationId);
        em.persist(receipt);
    }

    private static void receiptList(EntityManager em, String obligationId) {
        SwitchyardReceiptListEntity list = new SwitchyardReceiptListEntity();
        list.setEpoch(EPOCH);
        list.setSourceCluster(SOURCE);
        list.setRealmId("realm");
        list.setObligationId(obligationId);
        list.setAttemptId(UUID.randomUUID().toString());
        list.setListedObligationId(UUID.randomUUID().toString());
        em.persist(list);
    }

    private static void listedAttempt(EntityManager em, ClusterName holder, String obligationId) {
        SwitchyardListedAttemptEntity listed = new SwitchyardListedAttemptEntity();
        listed.setEpoch(EPOCH);
        listed.setRealmId("realm");
        listed.setAttemptId(UUID.randomUUID().toString());
        listed.setObligationId(obligationId);
        listed.setSourceCluster(holder);
        listed.setConfirmedObligationId(UUID.randomUUID().toString());
        em.persist(listed);
    }

    private String group(List<NewObligation> obligations) {
        String id = UUID.randomUUID().toString();
        inTransaction(em -> {
            DispatchStore.record(em, SOURCE, EPOCH, id, obligations, NOW, NOW);
            return null;
        });
        return id;
    }

    private static NewObligation obligation(String owner) {
        return new NewObligation(UUID.randomUUID().toString(), "realm", "USER_UPSERT", owner, null, null, null);
    }

    private long releaseRows() {
        return rows("SwitchyardReleaseEntity");
    }

    private long rows(String entity) {
        return inTransaction(em -> em.createQuery("SELECT COUNT(x) FROM " + entity + " x", Long.class).getSingleResult());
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
