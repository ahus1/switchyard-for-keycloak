// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.proxy.state.ProxyMembership.Outcome.CLOSED;
import static org.keycloak.switchyard.proxy.state.ProxyMembership.Outcome.FENCED;
import static org.keycloak.switchyard.proxy.state.ProxyMembership.Outcome.INVALID_VERSION;
import static org.keycloak.switchyard.proxy.state.ProxyMembership.Outcome.NOT_CONFIRMED;
import static org.keycloak.switchyard.proxy.state.ProxyMembership.Outcome.NOT_ISSUED;
import static org.keycloak.switchyard.proxy.state.ProxyMembership.Outcome.NO_SESSION;
import static org.keycloak.switchyard.proxy.state.ProxyMembership.Outcome.OK;
import static org.keycloak.switchyard.proxy.state.ProxyMembership.Outcome.PRIOR_INCARNATION;
import static org.keycloak.switchyard.proxy.state.ProxyMembership.Outcome.STALE;
import static org.keycloak.switchyard.proxy.state.ProxyMembership.Outcome.UNKNOWN_MEMBER;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.state.ControllerState.MemberState;

// R-PRX-125 to R-PRX-130, D-312
class ProxyMembershipTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-02T03:04:05Z"), ZoneOffset.UTC);

    @TempDir
    Path dir;

    private final InMemoryStateStore store = new InMemoryStateStore(Mode.BLUE, CLOCK);
    private final ProxyMembership membership = new ProxyMembership(store);

    private long join(ProxyMembership m, String pod, String incarnation, long observed) {
        var issued = m.issueCounter(pod, incarnation, observed);
        assertEquals(OK, issued.outcome());
        assertEquals(OK, m.register(pod, incarnation, issued.value()).outcome());
        return issued.value();
    }

    private ControllerState.Member member(String pod) {
        return store.current().controller().members().get(pod);
    }

    private void desired(long version) {
        var c = store.current().controller();
        store.compareAndSetController(c, new ControllerState(version, null, null, c.counterHighWater(), c.sessionHighWater(), c.members()));
    }

    @Test
    void issuingIsRetriedWithTheSameCounterAndDoesNotRegisterOrReplace() {
        var first = membership.issueCounter("pod", "a", 0);
        assertEquals(first, membership.issueCounter("pod", "a", 0), "a retry returns the issued counter");
        assertEquals(1, store.current().controller().counterHighWater());
        assertTrue(store.current().controller().members().isEmpty());

        assertEquals(OK, membership.register("pod", "a", first.value()).outcome());
        var second = membership.issueCounter("pod", "b", first.value());
        assertEquals(OK, second.outcome());
        assertEquals("a", member("pod").incarnationId(), "issuing does not replace the registered incarnation");
        assertEquals(first.value(), member("pod").registrationCounter());
    }

    @Test
    void issuingIsConditionalOnTheObservedRegistration() {
        long a = join(membership, "pod", "a", 0);
        assertEquals(STALE, membership.issueCounter("pod", "b", 0).outcome(), "based on an older registration");
        assertEquals(STALE, membership.issueCounter("pod", "b", a + 5).outcome());
        var b = membership.issueCounter("pod", "b", a);
        assertTrue(b.value() > a);
        // a newer registration invalidates a delayed request based on the old one
        join(membership, "pod", "c", a);
        assertEquals(STALE, membership.issueCounter("pod", "d", a).outcome());
    }

    @Test
    void aCounterIsBoundToItsIncarnationAndIssuedByThisProcess() {
        var a = membership.issueCounter("pod", "a", 0);
        assertEquals(NOT_ISSUED, membership.register("pod", "b", a.value()).outcome());
        assertEquals(NOT_ISSUED, membership.register("pod", "a", a.value() + 1).outcome());
        assertEquals(NOT_ISSUED, membership.register("other", "a", a.value()).outcome());
        assertEquals(OK, membership.register("pod", "a", a.value()).outcome());
    }

    @Test
    void anIdenticalRegistrationIsAcceptedAgainButNotWithAnotherCounter() {
        long a = join(membership, "pod", "a", 0);
        assertEquals(OK, membership.register("pod", "a", a).outcome());
        assertEquals(STALE, membership.register("pod", "a", a + 1).outcome());
        assertEquals(1, store.current().controller().members().size());
        assertEquals(a, store.current().controller().counterHighWater());
    }

    @Test
    void aRestartInTheSamePodReplacesTheIncarnationAndKeepsBoundedHistory() {
        long previous = 0;
        for (int i = 0; i <= ControllerState.MAX_PRIOR_INCARNATIONS + 3; i++) {
            previous = join(membership, "pod", "i" + i, previous);
        }
        var member = member("pod");
        assertEquals("i" + (ControllerState.MAX_PRIOR_INCARNATIONS + 3), member.incarnationId());
        assertEquals(ControllerState.MAX_PRIOR_INCARNATIONS, member.priorIncarnations().size());
        assertEquals(MemberState.ACTIVE, member.state());
        assertEquals(PRIOR_INCARNATION, membership.register("pod", "i" + (ControllerState.MAX_PRIOR_INCARNATIONS + 2), 1).outcome(), "recognized earlier one");
        assertEquals(PRIOR_INCARNATION, membership.issueCounter("pod", "i" + (ControllerState.MAX_PRIOR_INCARNATIONS + 2), previous).outcome());
    }

    @Test
    void aForgottenOldIncarnationStillCannotRegisterWithAnOldCounter() {
        long previous = 0;
        for (int i = 0; i < ControllerState.MAX_PRIOR_INCARNATIONS + 2; i++) {
            previous = join(membership, "pod", "i" + i, previous);
        }
        assertFalse(member("pod").priorIncarnations().contains("i0"), "i0 is dropped from the history");
        assertEquals(STALE, membership.register("pod", "i0", 1).outcome());
    }

    @Test
    void aDepartureClosesTheRegistrationAndAdvancesTheCounter() {
        long a = join(membership, "pod", "a", 0);
        var departed = membership.depart("pod", "a", a);
        assertEquals(OK, departed.outcome());
        assertTrue(departed.value() > a);
        assertEquals(MemberState.CLOSED, member("pod").state());
        assertEquals(departed.value(), member("pod").registrationCounter());
        assertEquals(CLOSED, membership.register("pod", "a", a).outcome(), "a retry cannot resurrect it");
        assertEquals(OK, membership.depart("pod", "a", a).outcome(), "a repeated departure is accepted");
        assertEquals(departed.value(), store.current().controller().counterHighWater(), "and changes nothing");
        assertEquals(CLOSED, membership.issueCounter("pod", "a", departed.value()).outcome());
        assertTrue(membership.acknowledged(0), "a closed member does not hold a barrier");
        join(membership, "pod", "b", departed.value());
        assertEquals(MemberState.ACTIVE, member("pod").state());
    }

    @Test
    void anEarlierIncarnationsDelayedDepartureDoesNotRemoveItsReplacement() {
        long a = join(membership, "pod", "a", 0);
        join(membership, "pod", "b", a);
        assertEquals(PRIOR_INCARNATION, membership.depart("pod", "a", a).outcome());
        assertEquals(STALE, membership.depart("pod", "unknown", a).outcome());
        assertEquals(UNKNOWN_MEMBER, membership.depart("nobody", "a", 1).outcome());
        assertEquals(MemberState.ACTIVE, member("pod").state());
        assertEquals("b", member("pod").incarnationId());
        assertEquals(STALE, membership.depart("pod", "b", a).outcome(), "an old counter does not close the current registration");
    }

    @Test
    void aRegistrationRacingADepartureIsOrderedByCounters() {
        long a = join(membership, "pod", "a", 0);
        var b = membership.issueCounter("pod", "b", a);
        var departed = membership.depart("pod", "a", a);
        assertEquals(STALE, membership.register("pod", "b", b.value()).outcome(), "issued before the departure advanced the counter");
        assertEquals(CLOSED, membership.register("pod", "a", a).outcome());
        long c = join(membership, "pod", "b", departed.value());
        assertTrue(c > departed.value());
        assertEquals("b", member("pod").incarnationId());
    }

    @Test
    void reportsAreOrderedAndOnlyTheCurrentSessionCounts() {
        join(membership, "pod", "a", 0);
        desired(5);
        assertFalse(membership.acknowledged(3));
        assertEquals(List.of("pod"), membership.unacknowledged(3));
        assertEquals(NO_SESSION, membership.report("pod", "a", 1, 1, 5).outcome(), "no session yet");

        long s1 = membership.openSession("pod", "a").value();
        assertEquals(OK, membership.report("pod", "a", s1, 2, 4).outcome());
        assertEquals(STALE, membership.report("pod", "a", s1, 2, 5).outcome(), "a repeated sample counter");
        assertEquals(STALE, membership.report("pod", "a", s1, 1, 5).outcome(), "a delayed sample");
        assertEquals(INVALID_VERSION, membership.report("pod", "a", s1, 3, 6).outcome());
        assertFalse(membership.acknowledged(5));
        assertEquals(OK, membership.report("pod", "a", s1, 3, 3).outcome());
        assertTrue(membership.acknowledged(4), "a delayed lower acknowledgement does not move it backwards");
        assertEquals(OK, membership.report("pod", "a", s1, 4, 5).outcome());
        assertTrue(membership.acknowledged(5));

        long s2 = membership.openSession("pod", "a").value();
        assertTrue(s2 > s1);
        assertEquals(NO_SESSION, membership.report("pod", "a", s1, 5, 5).outcome(), "a delayed report of the replaced session");
        assertFalse(membership.acknowledged(5), "the new session must report first");
        assertEquals(STALE, membership.report("pod", "a", s2, 4, 5).outcome(), "sample counters keep rising across sessions");
        assertEquals(OK, membership.report("pod", "a", s2, 5, 5).outcome());
        assertTrue(membership.acknowledged(5));
    }

    @Test
    void aNewIncarnationCountsOnlyAfterItReports() {
        long a = join(membership, "pod", "a", 0);
        desired(2);
        long s = membership.openSession("pod", "a").value();
        membership.report("pod", "a", s, 1, 2);
        assertTrue(membership.acknowledged(2));

        join(membership, "pod", "b", a);
        assertFalse(membership.acknowledged(2));
        assertEquals(PRIOR_INCARNATION, membership.report("pod", "a", s, 2, 2).outcome(), "the earlier incarnation's delayed report");
        assertEquals(PRIOR_INCARNATION, membership.openSession("pod", "a").outcome());
        assertEquals(NO_SESSION, membership.report("pod", "b", s, 1, 2).outcome(), "the old session is not the new incarnation's");
        long s2 = membership.openSession("pod", "b").value();
        membership.report("pod", "b", s2, 1, 2);
        assertTrue(membership.acknowledged(2));
        assertEquals(UNKNOWN_MEMBER, membership.openSession("pod", "x").outcome());
    }

    @Test
    void aFailedWriteAcknowledgesNothingAndLeavesAnEarlierStateUsable() throws IOException {
        var failing = new AtomicBoolean();
        var files = FileStateStore.open(dir, Mode.BLUE, CLOCK, (temp, target, bytes) -> {
            if (failing.get()) {
                throw new IOException("disk full");
            }
            FileStateStore.syncAndRename(temp, target, bytes);
        });
        var m = new ProxyMembership(files);
        var issued = m.issueCounter("pod", "a", 0);

        failing.set(true);
        assertThrows(StateStore.StateWriteException.class, () -> m.register("pod", "a", issued.value()));
        assertTrue(files.current().controller().members().isEmpty());
        failing.set(false);
        assertEquals(OK, m.register("pod", "a", issued.value()).outcome(), "the issued counter survives a failed registration");

        failing.set(true);
        long registered = issued.value();
        assertThrows(StateStore.StateWriteException.class, () -> m.depart("pod", "a", registered));
        assertThrows(StateStore.StateWriteException.class, () -> m.fence("pod", "a", registered, "ops", true));
        assertThrows(StateStore.StateWriteException.class, () -> m.openSession("pod", "a"));
        assertThrows(StateStore.StateWriteException.class, () -> m.issueCounter("pod", "b", registered));
        assertEquals(MemberState.ACTIVE, files.current().controller().members().get("pod").state());
        assertEquals(registered, files.current().controller().counterHighWater());
        failing.set(false);
        assertEquals(OK, m.depart("pod", "a", registered).outcome());
    }

    @Test
    void aControllerRestartKeepsMembersCountersAndIncarnationsButNotSessions() throws IOException {
        var first = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        var m1 = new ProxyMembership(first);
        long a = join(m1, "pod", "a", 0);
        long b = join(m1, "pod", "b", a);
        long s1 = m1.openSession("pod", "b").value();
        var pending = m1.issueCounter("pod", "c", b);
        desired(0);
        assertEquals(OK, m1.report("pod", "b", s1, 1, 0).outcome());

        var second = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        var m2 = new ProxyMembership(second);
        assertEquals(MemberState.ACTIVE, second.current().controller().members().get("pod").state());
        assertEquals(List.of("a"), second.current().controller().members().get("pod").priorIncarnations());
        assertEquals(List.of("pod"), m2.unacknowledged(0), "a barrier needs fresh reports");
        assertEquals(NO_SESSION, m2.report("pod", "b", s1, 2, 0).outcome(), "the old session's delayed report is discarded");
        assertEquals(PRIOR_INCARNATION, m2.register("pod", "a", 1).outcome());
        assertEquals(NOT_ISSUED, m2.register("pod", "c", pending.value()).outcome(), "an unregistered counter is not remembered");

        long s2 = m2.openSession("pod", "b").value();
        assertTrue(s2 > s1, "a new session starts above the reserved ones");
        assertEquals(OK, m2.report("pod", "b", s2, 1, 0).outcome());
        assertTrue(m2.acknowledged(0));
        var again = m2.issueCounter("pod", "c", b);
        assertTrue(again.value() > pending.value(), "counters never repeat");
        assertTrue(again.value() > b);
    }

    @Test
    void anExternalFenceNeedsConfirmationAndExcludesTheMemberPersistently() throws IOException {
        var files = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        var m = new ProxyMembership(files);
        long a = join(m, "pod", "a", 0);
        long otherCounter = join(m, "other", "x", 0);
        long s = m.openSession("pod", "a").value();
        m.report("pod", "a", s, 1, 0);
        assertEquals(List.of("other"), m.unacknowledged(0));

        assertEquals(NOT_CONFIRMED, m.fence("pod", "a", a, "ops", false).outcome());
        assertEquals(NOT_CONFIRMED, m.fence("pod", "a", a, " ", true).outcome());
        assertEquals(UNKNOWN_MEMBER, m.fence("nobody", "a", 1, "ops", true).outcome());
        assertEquals(MemberState.ACTIVE, files.current().controller().members().get("pod").state());

        var fenced = m.fence("other", "x", otherCounter, "ops", true);
        assertEquals(OK, fenced.outcome());
        assertTrue(fenced.value() > a);
        assertTrue(m.acknowledged(0));
        assertEquals(OK, m.fence("other", "x", otherCounter, "ops", true).outcome(), "fencing again changes nothing");
        assertEquals(fenced.value(), files.current().controller().counterHighWater());
        assertEquals(FENCED, m.openSession("other", "x").outcome());
        assertEquals(FENCED, m.register("other", "x", fenced.value() + 1).outcome());
        assertEquals(FENCED, m.issueCounter("other", "x", fenced.value()).outcome());
        assertEquals(FENCED, m.depart("other", "x", a).outcome());

        var restarted = new ProxyMembership(FileStateStore.open(dir, Mode.BLUE, CLOCK));
        assertEquals(FENCED, restarted.openSession("other", "x").outcome());
        assertEquals(List.of("pod"), restarted.unacknowledged(0), "the other member is still known and needs a fresh report");
    }

    @Test
    void anIssuedCounterMustStillMatchTheRegistrationItWasIssuedAgainst() {
        long a = join(membership, "pod", "a", 0);
        var b = membership.issueCounter("pod", "b", a);
        var c = membership.issueCounter("pod", "c", a);
        assertTrue(c.value() > b.value());
        assertEquals(OK, membership.register("pod", "b", b.value()).outcome());
        assertEquals(STALE, membership.register("pod", "c", c.value()).outcome(), "c's larger counter does not replace b");
        assertEquals("b", member("pod").incarnationId());

        // the other arrival order
        var d = membership.issueCounter("pod", "d", b.value());
        var e = membership.issueCounter("pod", "e", b.value());
        assertEquals(OK, membership.register("pod", "e", e.value()).outcome());
        assertEquals(STALE, membership.register("pod", "d", d.value()).outcome());
        assertEquals("e", member("pod").incarnationId());
    }

    @Test
    void twoFirstArrivalsInOnePodAdmitOnlyTheFirst() {
        var a = membership.issueCounter("pod", "a", 0);
        var b = membership.issueCounter("pod", "b", 0);
        assertEquals(OK, membership.register("pod", "b", b.value()).outcome());
        assertEquals(STALE, membership.register("pod", "a", a.value()).outcome(), "a was issued against no member, but b is registered");
        assertEquals("b", member("pod").incarnationId());
    }

    @Test
    void aFenceOfAnotherIncarnationOrRegistrationExcludesNobody() throws IOException {
        var files = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        var m = new ProxyMembership(files);
        long a = join(m, "pod", "a", 0);
        long b = join(m, "pod", "b", a);
        long s = m.openSession("pod", "b").value();
        m.report("pod", "b", s, 1, 0);

        assertEquals(PRIOR_INCARNATION, m.fence("pod", "a", a, "ops", true).outcome(), "a delayed fence of the replaced incarnation");
        assertEquals(STALE, m.fence("pod", "zzz", b, "ops", true).outcome());
        assertEquals(STALE, m.fence("pod", "b", a, "ops", true).outcome(), "right incarnation, other registration");
        assertEquals(MemberState.ACTIVE, files.current().controller().members().get("pod").state());
        assertEquals(b, files.current().controller().counterHighWater());
        assertTrue(m.acknowledged(0));

        var fenced = m.fence("pod", "b", b, "ops", true);
        assertEquals(OK, fenced.outcome());
        assertEquals(OK, m.fence("pod", "b", b, "ops", true).outcome(), "a retry after the counter advanced");
        assertEquals(fenced.value(), files.current().controller().counterHighWater());

        var restarted = new ProxyMembership(FileStateStore.open(dir, Mode.BLUE, CLOCK));
        assertEquals(OK, restarted.fence("pod", "b", b, "ops", true).outcome());
        assertEquals(FENCED, restarted.openSession("pod", "b").outcome());
    }

    @Test
    void aFenceDoesNotExcludeAReplacementThatRegisteredAfterTheObservation() {
        long a = join(membership, "pod", "a", 0);
        var departed = membership.depart("pod", "a", a);
        join(membership, "pod", "b", departed.value());
        assertEquals(PRIOR_INCARNATION, membership.fence("pod", "a", departed.value(), "ops", true).outcome());
        assertEquals(MemberState.ACTIVE, member("pod").state());
        assertEquals(List.of("pod"), membership.unacknowledged(0));
    }

    @Test
    void aClosedIncarnationIsNotFenced() {
        long a = join(membership, "pod", "a", 0);
        var departed = membership.depart("pod", "a", a);
        assertEquals(CLOSED, membership.fence("pod", "a", departed.value(), "ops", true).outcome());
        assertEquals(MemberState.CLOSED, member("pod").state());
    }

    @Test
    void aFailedFenceWriteLeavesTheMemberActive() throws IOException {
        var failing = new AtomicBoolean();
        var files = FileStateStore.open(dir, Mode.BLUE, CLOCK, (temp, target, bytes) -> {
            if (failing.get()) {
                throw new IOException("disk full");
            }
            FileStateStore.syncAndRename(temp, target, bytes);
        });
        var m = new ProxyMembership(files);
        long a = join(m, "pod", "a", 0);
        failing.set(true);
        assertThrows(StateStore.StateWriteException.class, () -> m.fence("pod", "a", a, "ops", true));
        assertEquals(MemberState.ACTIVE, files.current().controller().members().get("pod").state());
        assertEquals(List.of("pod"), m.unacknowledged(0));
        failing.set(false);
        assertEquals(OK, m.fence("pod", "a", a, "ops", true).outcome());
    }

    @Test
    void aNewIncarnationJoinsAfterTheOldOneWasFenced() throws IOException {
        var files = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        var m = new ProxyMembership(files);
        long a = join(m, "pod", "a", 0);
        var c = files.current().controller();
        files.compareAndSetController(c, new ControllerState(3, null, null, c.counterHighWater(), c.sessionHighWater(), c.members()));
        long s = m.openSession("pod", "a").value();
        m.report("pod", "a", s, 1, 3);
        long fenced = m.fence("pod", "a", a, "ops", true).value();
        assertTrue(m.acknowledged(3));

        assertEquals(STALE, m.issueCounter("pod", "b", a).outcome(), "based on the registration before the fence");
        var issued = m.issueCounter("pod", "b", fenced);
        assertEquals(OK, issued.outcome());
        assertEquals(MemberState.FENCED, files.current().controller().members().get("pod").state(), "issuing does not lift the fence");
        assertEquals(OK, m.register("pod", "b", issued.value()).outcome());

        var member = files.current().controller().members().get("pod");
        assertEquals(MemberState.ACTIVE, member.state());
        assertEquals("b", member.incarnationId());
        assertEquals(List.of("a"), member.priorIncarnations());
        assertFalse(m.acknowledged(3), "the member counts again and must report");
        assertEquals(NO_SESSION, m.report("pod", "b", s, 2, 3).outcome(), "the old session is cleared");

        assertEquals(PRIOR_INCARNATION, m.register("pod", "a", a).outcome());
        assertEquals(PRIOR_INCARNATION, m.issueCounter("pod", "a", issued.value()).outcome());
        assertEquals(PRIOR_INCARNATION, m.report("pod", "a", s, 3, 3).outcome());
        assertEquals(PRIOR_INCARNATION, m.fence("pod", "a", a, "ops", true).outcome());
        assertEquals(PRIOR_INCARNATION, m.depart("pod", "a", a).outcome());
        assertEquals(MemberState.ACTIVE, files.current().controller().members().get("pod").state());

        long s2 = m.openSession("pod", "b").value();
        assertEquals(OK, m.report("pod", "b", s2, 1, 3).outcome());
        assertTrue(m.acknowledged(3));

        var restarted = new ProxyMembership(FileStateStore.open(dir, Mode.BLUE, CLOCK));
        assertEquals(List.of("pod"), restarted.unacknowledged(3));
        assertEquals(PRIOR_INCARNATION, restarted.register("pod", "a", a).outcome());
        assertEquals(OK, restarted.register("pod", "b", issued.value()).outcome());
    }

    @Test
    void aReplacementIssuedBeforeTheFenceCannotJoinAgainstTheOlderRegistration() {
        long a = join(membership, "pod", "a", 0);
        var b = membership.issueCounter("pod", "b", a);
        long fenced = membership.fence("pod", "a", a, "ops", true).value();
        assertEquals(STALE, membership.register("pod", "b", b.value()).outcome());
        assertEquals(MemberState.FENCED, member("pod").state());
        long c = join(membership, "pod", "b", fenced);
        assertTrue(c > fenced);
    }

    @Test
    void instanceAndIncarnationIdsContainingSeparatorsDoNotCollide() {
        var first = membership.issueCounter("a\nb", "c", 0);
        var second = membership.issueCounter("a", "b\nc", 0);
        assertEquals(OK, membership.register("a", "b\nc", second.value()).outcome());
        assertEquals(OK, membership.register("a\nb", "c", first.value()).outcome());
    }

    @Test
    void aStaleCounterRequestNamesTheCurrentRegistrationSoARestartedProcessCanJoin() {
        long a = join(membership, "pod", "a", 0);
        var stale = membership.issueCounter("pod", "b", 0);
        assertEquals(STALE, stale.outcome());
        assertEquals(a, stale.value());
        join(membership, "pod", "b", stale.value());
        assertEquals("b", member("pod").incarnationId());
    }

    @Test
    void theLatestSamplePairsTheAppliedVersionWithItsCountsAndIgnoresDelayedOnes() {
        join(membership, "pod", "a", 0);
        desired(3);
        long s = membership.openSession("pod", "a").value();
        assertNull(membership.latestSample("pod"));

        assertEquals(OK, membership.report("pod", "a", s, 2, 3, java.util.Map.of("BLUE", 4L)).outcome());
        assertEquals(STALE, membership.report("pod", "a", s, 1, 2, java.util.Map.of("BLUE", 0L)).outcome());
        assertEquals(new ProxyMembership.Sample(2, 3L, java.util.Map.of("BLUE", 4L)), membership.latestSample("pod"));

        assertEquals(OK, membership.report("pod", "a", s, 3, 3, java.util.Map.of("BLUE", 1L)).outcome());
        assertEquals(java.util.Map.of("BLUE", 1L), membership.latestSample("pod").inFlight());

        long next = membership.openSession("pod", "a").value();
        assertNull(membership.latestSample("pod"));
        assertEquals(NO_SESSION, membership.report("pod", "a", s, 4, 3, java.util.Map.of("BLUE", 0L)).outcome());
        assertNull(membership.latestSample("pod"));
        assertEquals(OK, membership.report("pod", "a", next, 4, 3).outcome());
        assertEquals(java.util.Map.of(), membership.latestSample("pod").inFlight());
    }

    private static ProxyCounters counts(long held, String key, long unknown) {
        return ProxyCounters.of(java.util.Map.of("BLUE", new ProxyCounters.Target(held, 0, 0)), java.util.Map.of(), null, java.util.Map.of(key, unknown));
    }

    @Test
    void anIncarnationsLatestCountsReplaceEarlierOnesIgnoreDelayedOnesAndSurviveLeavingButNotARestart() {
        long registration = join(membership, "pod", "a", 0);
        assertNull(membership.latestCounters("pod"), "missing, not zero");
        long s = membership.openSession("pod", "a").value();

        assertEquals(OK, membership.report("pod", "a", s, 1, 0L, null, java.util.Map.of(), counts(2, "k", 1)).outcome());
        assertEquals(OK, membership.report("pod", "a", s, 3, 0L, null, java.util.Map.of(), counts(5, "k", 4)).outcome());
        assertEquals(STALE, membership.report("pod", "a", s, 2, 0L, null, java.util.Map.of(), counts(9, "k", 9)).outcome());
        assertEquals(5, membership.latestCounters("pod").counters().targets().get("BLUE").held(), "a delayed sample does not replace a newer one");
        assertEquals(OK, membership.report("pod", "a", s, 4, 0L, null, java.util.Map.of()).outcome());
        assertEquals(4L, membership.latestCounters("pod").counters().unknown().get("k"), "a report without counts keeps the earlier counts and is not zero");

        var departed = membership.depart("pod", "a", registration);
        assertTrue(departed.ok());
        assertEquals(5, membership.latestCounters("pod").counters().targets().get("BLUE").held(), "a closed member keeps its last counts");

        join(membership, "pod", "b", departed.value());
        assertNull(membership.latestCounters("pod"), "a new incarnation has no counts of the earlier one");
        assertNull(new ProxyMembership(store).latestCounters("pod"), "a controller restart starts without counts");
    }

    @Test
    void aSampleWithoutAVersionAcknowledgesNothingNotEvenVersionZeroAndKeepsAnEarlierAcknowledgement() {
        join(membership, "pod", "a", 0);
        long s = membership.openSession("pod", "a").value();

        assertEquals(OK, membership.report("pod", "a", s, 1, (Long) null, java.util.Map.of("BLUE", 2L)).outcome());
        assertFalse(membership.acknowledged(0));
        assertEquals(java.util.List.of("pod"), membership.unacknowledged(0));
        assertNull(membership.latestSample("pod").appliedVersion());

        assertEquals(OK, membership.report("pod", "a", s, 2, 0).outcome());
        assertTrue(membership.acknowledged(0));
        desired(3);
        assertEquals(OK, membership.report("pod", "a", s, 3, 3).outcome());
        assertEquals(OK, membership.report("pod", "a", s, 4, (Long) null, java.util.Map.of()).outcome());
        assertTrue(membership.acknowledged(3));
        assertNull(membership.latestSample("pod").appliedVersion());

        assertEquals(STALE, membership.report("pod", "a", s, 4, (Long) null, java.util.Map.of()).outcome());
        long next = membership.openSession("pod", "a").value();
        assertEquals(OK, membership.report("pod", "a", next, 5, (Long) null, java.util.Map.of()).outcome());
        assertFalse(membership.acknowledged(0));
    }

    // R-STA-38, R-MET-33
    @Test
    void aProxyWithoutContactIsCountedUntilItReportsDepartsOrIsFencedAndNeverFencedByTheTimeout() {
        var nanos = new AtomicLong();
        var m = new ProxyMembership(store, nanos::get);
        var registry = new SimpleMeterRegistry();
        ControllerMetrics.register(registry, m);
        var gauge = registry.get("switchyard.controller.proxies.disconnected").gauge();
        long counterA = join(m, "a", "a-i", 0);
        long sessionA = m.openSession("a", "a-i").value();
        long counterB = join(m, "b", "b-i", 0);
        m.openSession("b", "b-i");
        assertEquals(0, gauge.value());
        assertTrue(gauge.getId().getTags().isEmpty());

        nanos.addAndGet(ProxyMembership.CONTACT_TIMEOUT.toNanos() - 1);
        assertEquals(0, gauge.value(), "within the timeout");
        nanos.addAndGet(2);
        assertEquals(List.of("a", "b"), m.disconnected());
        assertEquals(MemberState.ACTIVE, member("a").state(), "a timeout does not fence");

        assertEquals(OK, m.report("a", "a-i", sessionA, 1, 0L, java.util.Map.of()).outcome());
        assertEquals(List.of("b"), m.disconnected());
        assertEquals(OK, m.depart("b", "b-i", counterB).outcome());
        assertEquals(0, gauge.value(), "a departed proxy is safely gone");
        nanos.addAndGet(ProxyMembership.CONTACT_TIMEOUT.toNanos() + 1);
        assertEquals(1, gauge.value());
        assertEquals(OK, m.fence("a", "a-i", counterA, "op", true).outcome());
        assertEquals(0, gauge.value(), "a fenced proxy is not counted");
    }
}
