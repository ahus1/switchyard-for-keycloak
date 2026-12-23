// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.ingestion.InMemorySequencer;
import org.keycloak.switchyard.proxy.queue.InMemoryEventStore;
import org.keycloak.switchyard.proxy.routing.CutoverCoordination;
import org.keycloak.switchyard.proxy.routing.Routing;
import org.keycloak.switchyard.proxy.state.AppliedState;
import org.keycloak.switchyard.proxy.state.CaptureBarrier;
import org.keycloak.switchyard.proxy.state.ControllerState;
import org.keycloak.switchyard.proxy.state.ControllerStatus;
import org.keycloak.switchyard.proxy.state.ControllerStatus.Connection;
import org.keycloak.switchyard.proxy.state.ControllerStatus.Delay;
import org.keycloak.switchyard.proxy.state.ControllerStatus.Freeze;
import org.keycloak.switchyard.proxy.state.ControllerStatus.Warning;
import org.keycloak.switchyard.proxy.state.InMemoryStateStore;
import org.keycloak.switchyard.proxy.state.ProxyMembership;
import org.keycloak.switchyard.proxy.state.StateStore;

/** What the status shows of the route (R-STA-28) and of the known proxies (R-STA-35, R-STA-36, R-STA-38). */
class StatusResponseTest {

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    private JsonNode node(CaptureRoute route, boolean peerConfigured, Boolean peerReachable) {
        return mapper.valueToTree(new StatusResponse.Node("a", CaptureState.RECORDING, route, peerConfigured, peerReachable, "kc", null, List.of(), null, false));
    }

    @Test
    void showsTheRouteOfANodeAndWhetherItReachesTheOtherCluster() {
        JsonNode node = node(CaptureRoute.DIRECT, true, true);
        assertEquals("direct", node.path("route").asText());
        assertEquals(true, node.path("peerConfigured").asBoolean());
        assertEquals(true, node.path("peerReachable").asBoolean());
    }

    @Test
    void leavesOutTheReachabilityUntilTheNodeChecked() {
        JsonNode node = node(CaptureRoute.PROXY, true, null);
        assertEquals("proxy", node.path("route").asText());
        assertEquals(true, node.path("peerConfigured").asBoolean());
        assertFalse(node.has("peerReachable"));
    }

    @Test
    void distinguishesAnUnconfiguredPeerFromAnUnreachableOne() {
        JsonNode unconfigured = node(CaptureRoute.PROXY, false, false);
        JsonNode unreachable = node(CaptureRoute.PROXY, true, false);
        assertFalse(unconfigured.path("peerConfigured").asBoolean());
        assertEquals(true, unreachable.path("peerConfigured").asBoolean());
        assertFalse(unconfigured.path("peerReachable").asBoolean());
        assertFalse(unreachable.path("peerReachable").asBoolean());
    }

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-02T03:04:05Z"), ZoneOffset.UTC);

    private final AtomicLong nanos = new AtomicLong();
    private final java.util.concurrent.atomic.AtomicReference<String> hash = new java.util.concurrent.atomic.AtomicReference<>("h");
    private final AtomicLong rulesRevision = new AtomicLong();

    private record Rig(StateStore store, ProxyMembership membership, CaptureBarrier barrier, CutoverCoordination coordination, ControllerStatus status) {
    }

    private Rig rig(StateStore store) {
        var membership = new ProxyMembership(store, nanos::get);
        var barrier = new CaptureBarrier(store, membership, rulesRevision::get, () -> "h", () -> {
            var answers = new EnumMap<ClusterName, CaptureState>(ClusterName.class);
            for (ClusterName cluster : ClusterName.values()) {
                answers.put(cluster, store.current().capture());
            }
            return CompletableFuture.completedFuture(answers);
        }, state -> true, CLOCK);
        var coordination = new CutoverCoordination(store, membership, new InMemoryEventStore(new InMemorySequencer(), CLOCK)::stats, cluster -> true);
        var status = new ControllerStatus(store, membership, hash::get, barrier::blockers, barrier::releaseWarnings,
                state -> state.closing(CLOCK.instant()) ? coordination.proxiesWaiting(Routing.defaultCluster(state.mode()).peer()) : List.of());
        return new Rig(store, membership, barrier, coordination, status);
    }

    private Rig sleeping() {
        var store = new InMemoryStateStore(Mode.BLUE, CLOCK);
        store.setCapture(CaptureState.SLEEPING, "test");
        return rig(store);
    }

    private Rig draining() {
        var store = new InMemoryStateStore(Mode.BLUE, CLOCK);
        store.setCapture(CaptureState.SLEEPING, "test");
        assertTrue(store.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test", "test", null, CLOCK.instant().minusSeconds(1)));
        hash.set(null);
        return rig(store);
    }

    private static long join(Rig r, String pod) {
        long counter = r.membership().issueCounter(pod, pod + "-i", 0).value();
        assertEquals(ProxyMembership.Outcome.OK, r.membership().register(pod, pod + "-i", counter).outcome());
        return r.membership().openSession(pod, pod + "-i").value();
    }

    private void report(Rig r, String pod, long session, long sample, long version) {
        report(r, pod, session, sample, version, new AppliedState(Mode.BLUE, CaptureBarrier.frozen(r.store().current()), hash.get(), null));
    }

    private void report(Rig r, String pod, long session, long sample, long version, AppliedState applied) {
        assertTrue(r.membership().report(pod, pod + "-i", session, sample, Long.valueOf(version), applied, Map.of("BLUE", 0L, "GREEN", 0L)).ok());
    }

    private static long version(Rig r) {
        return r.store().current().controller().desiredVersion();
    }

    private static ControllerStatus.Proxy proxy(ControllerStatus.View view, String pod) {
        return view.proxies().stream().filter(p -> p.instanceId().equals(pod)).findFirst().orElseThrow();
    }

    @Test
    void showsNoControllerViewWhileNoProxyWasEverKnownAndNothingIsPending() {
        assertNull(sleeping().status().view());
    }

    @Test
    void theAgeOfTheDesiredVersionCountsFromWhenTheStatusFirstSawItAndRestartsWithEachNewVersion() {
        Rig r = sleeping();
        join(r, "a");
        assertEquals(0, r.status().view().desiredAgeMillis());
        nanos.addAndGet(3_000_000_000L);
        assertEquals(3_000, r.status().view().desiredAgeMillis());
        assertEquals(CaptureBarrier.Kind.PENDING, r.barrier().requestStart("op").kind());
        assertEquals(0, r.status().view().desiredAgeMillis(), "a new version is young again");
        nanos.addAndGet(500_000_000L);
        assertEquals(500, r.status().view().desiredAgeMillis());
    }

    @Test
    void showsAPendingStartWithTheBlockingProxiesAndEachProxysAppliedStateRulesAndHash() throws Exception {
        Rig r = sleeping();
        long a = join(r, "a");
        long b = join(r, "b");
        report(r, "a", a, 1, version(r));
        report(r, "b", b, 1, version(r), new AppliedState(Mode.BLUE, false, "old", "old-rules"));

        var before = r.status().view();
        assertEquals(Freeze.NOT_FROZEN, before.freeze());
        assertEquals(new AppliedState(Mode.BLUE, false, "h", null), proxy(before, "a").applied());
        assertEquals(new AppliedState(Mode.BLUE, false, "old", "old-rules"), proxy(before, "b").applied(), "a lagging proxy shows the rules it really applies");
        assertEquals(List.of(), proxy(before, "a").delays());
        assertEquals(List.of(Delay.RULES), proxy(before, "b").delays());
        assertEquals(List.of(Warning.RULES_DIFFER), before.warnings());

        assertEquals(CaptureBarrier.Kind.PENDING, r.barrier().requestStart("op").kind());
        long frozen = version(r);
        var pending = r.status().view();
        assertEquals(Freeze.FREEZING, pending.freeze());
        assertEquals(CaptureState.RECORDING, pending.pendingCapture().target());
        assertEquals(frozen, pending.pendingCapture().version());
        assertEquals("op", pending.pendingCapture().by());
        assertEquals(List.of("a", "b"), pending.pendingCapture().waitingFor());
        assertEquals(List.of(Delay.CAPTURE_FREEZE), proxy(pending, "a").delays());

        report(r, "a", a, 2, frozen);
        var partial = r.status().view();
        assertEquals(List.of("b"), partial.pendingCapture().waitingFor());
        assertEquals(List.of(), proxy(partial, "a").delays());
        assertEquals(frozen, proxy(partial, "a").appliedVersion());
        assertTrue(proxy(partial, "a").applied().frozen());
        assertEquals(List.of(Delay.CAPTURE_FREEZE, Delay.RULES), proxy(partial, "b").delays());
        assertEquals(Freeze.FREEZING, partial.freeze());

        report(r, "b", b, 2, frozen, new AppliedState(Mode.BLUE, true, "h", null));
        assertEquals(CaptureBarrier.Kind.RECORDING, r.barrier().evaluate().kind());
        var recording = r.status().view();
        assertEquals(Freeze.FROZEN, recording.freeze());
        assertNull(recording.pendingCapture());
        assertEquals(List.of(), recording.warnings());
        JsonNode json = mapper.valueToTree(recording);
        assertEquals("h", json.path("proxies").get(1).path("applied").path("rulesHash").asText());
        assertFalse(json.path("proxies").get(1).path("applied").has("rules"));
    }

    @Test
    void aProxyThatJoinsWhileRecordingOrAfterAControllerRestartKeepsTheFreezeUnconfirmedUntilItReportsItsAppliedFreeze() {
        Rig r = sleeping();
        long a = join(r, "a");
        report(r, "a", a, 1, version(r));
        assertEquals(CaptureBarrier.Kind.PENDING, r.barrier().requestStart("op").kind());
        report(r, "a", a, 2, version(r));
        assertEquals(CaptureBarrier.Kind.RECORDING, r.barrier().evaluate().kind());
        assertEquals(Freeze.FROZEN, r.status().view().freeze());

        long b = join(r, "b");
        var joined = r.status().view();
        assertEquals(Freeze.FREEZING, joined.freeze(), "a joined proxy applied nothing yet");
        assertNull(proxy(joined, "b").applied());
        assertEquals(List.of(Delay.CAPTURE_FREEZE, Delay.RULES), proxy(joined, "b").delays());
        report(r, "b", b, 1, version(r), new AppliedState(Mode.BLUE, false, "h", null));
        assertEquals(Freeze.FREEZING, r.status().view().freeze(), "an applied state that does not freeze does not confirm it");
        report(r, "b", b, 2, version(r), new AppliedState(Mode.BLUE, true, "h", null));
        assertEquals(Freeze.FROZEN, r.status().view().freeze());

        Rig restarted = rig(r.store());
        var view = restarted.status().view();
        assertEquals(Freeze.FREEZING, view.freeze(), "after a restart every proxy must confirm again");
        assertNull(proxy(view, "a").applied());
        assertNull(proxy(view, "a").appliedVersion());
        assertEquals(Freeze.FREEZING, view.freeze());
        long sessionA = restarted.membership().openSession("a", "a-i").value();
        long sessionB = restarted.membership().openSession("b", "b-i").value();
        report(restarted, "a", sessionA, 1, version(restarted));
        assertEquals(Freeze.FREEZING, restarted.status().view().freeze());
        report(restarted, "b", sessionB, 1, version(restarted));
        assertEquals(Freeze.FROZEN, restarted.status().view().freeze());
        var fenced = restarted.membership();
        long registration = restarted.store().current().controller().members().get("b").registrationCounter();
        assertTrue(fenced.fence("b", "b-i", registration, "op", true).ok());
        assertEquals(Freeze.FROZEN, restarted.status().view().freeze(), "a fenced proxy is safely gone");
    }

    @Test
    void anAppliedStateWithoutRulesIsKnownAndDiffersFromAnUnknownOneAndOnlyTheLatestAcceptedSampleCounts() {
        Rig r = sleeping();
        long a = join(r, "a");
        long other = join(r, "b");

        assertNull(proxy(r.status().view(), "a").applied(), "unknown before the first report");
        assertEquals(List.of(Delay.RULES), proxy(r.status().view(), "a").delays(), "unknown rules cannot be told equal to the rules in force");

        report(r, "a", a, 5, version(r), new AppliedState(Mode.BLUE, false, null, null));
        var none = proxy(r.status().view(), "a");
        assertEquals(new AppliedState(Mode.BLUE, false, null, null), none.applied(), "no custom rules is a known state");
        assertEquals(List.of(Delay.RULES), none.delays(), "it differs from the rules in force");

        assertEquals(ProxyMembership.Outcome.STALE, r.membership().report("a", "a-i", a, 4, Long.valueOf(version(r)),
                new AppliedState(Mode.GREEN, true, "x", "x-rules"), Map.of()).outcome());
        assertEquals(ProxyMembership.Outcome.STALE, r.membership().report("a", "a-i", a, 5, Long.valueOf(version(r)),
                new AppliedState(Mode.GREEN, true, "x", "x-rules"), Map.of()).outcome());
        assertEquals(ProxyMembership.Outcome.NO_SESSION, r.membership().report("a", "a-i", a + 99, 6, Long.valueOf(version(r)),
                new AppliedState(Mode.GREEN, true, "x", "x-rules"), Map.of()).outcome());
        assertEquals(ProxyMembership.Outcome.INVALID_VERSION, r.membership().report("a", "a-i", a, 6, null, new AppliedState(Mode.GREEN, true, "x", null), Map.of()).outcome(),
                "a state needs the version it belongs to");
        assertEquals(none.applied(), proxy(r.status().view(), "a").applied());

        report(r, "a", a, 6, version(r), new AppliedState(Mode.BLUE, false, "h", "text"));
        report(r, "a", a, 7, version(r), new AppliedState(Mode.BLUE, false, "h", null));
        assertEquals("text", proxy(r.status().view(), "a").applied().rules(), "the text of the same hash is kept");
        report(r, "a", a, 8, version(r), new AppliedState(Mode.BLUE, false, "h2", null));
        assertNull(proxy(r.status().view(), "a").applied().rules(), "a changed hash without text leaves the text unknown");
        assertEquals("h2", proxy(r.status().view(), "a").applied().rulesHash());

        assertTrue(r.membership().report("a", "a-i", a, 9, null, Map.of()).ok());
        assertEquals("h2", proxy(r.status().view(), "a").applied().rulesHash(), "a sample that applied nothing keeps the session's earlier state");
        assertNull(proxy(r.status().view(), "b").applied(), "another proxy is unaffected");
        assertTrue(other > 0);
    }

    @Test
    void aLowerVersionInALaterSampleNeverReplacesTheStateOfTheHighestVersionButStaysTheLatestSample() {
        Rig r = sleeping();
        long a = join(r, "a");
        var seeded = r.store().current().controller();
        assertTrue(r.store().compareAndSetController(seeded, seeded.published(5, null)));
        var newer = new AppliedState(Mode.BLUE, true, "h", "new-rules");
        var older = new AppliedState(Mode.BLUE, false, "old", "old-rules");

        report(r, "a", a, 1, 5, newer);
        report(r, "a", a, 2, 3, older);
        assertEquals(5L, r.membership().appliedVersion("a"));
        assertEquals(newer, r.membership().appliedState("a"));
        assertEquals(new ProxyMembership.Sample(2, 3L, older, Map.of("BLUE", 0L, "GREEN", 0L)), r.membership().latestSample("a"), "closing counts read the actual latest sample");
        assertEquals(newer, proxy(r.status().view(), "a").applied());
        assertEquals(5L, proxy(r.status().view(), "a").appliedVersion());

        var same = new AppliedState(Mode.BLUE, true, "h", "new-rules-again");
        report(r, "a", a, 3, 5, same);
        assertEquals(same, r.membership().appliedState("a"), "a later sample of the same version is newer");
        report(r, "a", a, 4, 2, older);
        assertEquals(same, proxy(r.status().view(), "a").applied());
    }

    @Test
    void aHigherVersionWithoutItsStateDoesNotInheritTheFreezeOrRulesOfAnOlderVersion() {
        Rig r = sleeping();
        long a = join(r, "a");
        assertEquals(CaptureBarrier.Kind.PENDING, r.barrier().requestStart("op").kind());
        long frozen = version(r);
        report(r, "a", a, 1, frozen, new AppliedState(Mode.BLUE, true, "h", null));
        assertEquals(CaptureBarrier.Kind.RECORDING, r.barrier().evaluate().kind());
        assertEquals(Freeze.FROZEN, r.status().view().freeze());

        var seeded = r.store().current().controller();
        assertTrue(r.store().compareAndSetController(seeded, seeded.published(frozen + 1, null)));
        assertTrue(r.membership().report("a", "a-i", a, 2, Long.valueOf(frozen + 1), Map.of()).ok());

        assertEquals(frozen + 1, r.membership().appliedVersion("a"));
        assertNull(r.membership().appliedState("a"), "the kept state belongs to an older version");
        var view = r.status().view();
        assertEquals(Freeze.FREEZING, view.freeze(), "the old freeze does not confirm the newer version");
        assertNull(proxy(view, "a").applied());
        assertEquals(List.of(Delay.CAPTURE_FREEZE, Delay.RULES), proxy(view, "a").delays());

        assertTrue(r.membership().report("a", "a-i", a, 3, Long.valueOf(frozen + 1), Map.of()).ok());
        assertNull(r.membership().appliedState("a"));
        report(r, "a", a, 4, frozen + 1, new AppliedState(Mode.BLUE, true, "h", null));
        assertEquals(Freeze.FROZEN, r.status().view().freeze());
        assertTrue(r.membership().report("a", "a-i", a, 5, Long.valueOf(frozen + 1), Map.of()).ok());
        assertEquals(Freeze.FROZEN, r.status().view().freeze(), "the same version without a state keeps its own state");
    }

    @Test
    void aControllerRoleShowsItsViewWithoutAnyKnownProxyWhileTheMonolithShowsNone() {
        var store = new InMemoryStateStore(Mode.BLUE, CLOCK);
        var membership = new ProxyMembership(store, nanos::get);
        var monolith = new ControllerStatus(store, membership, () -> null, List::of, List::of, state -> List.of());
        var role = new ControllerStatus(store, membership, () -> null, List::of, List::of, state -> List.of(), true);
        assertNull(monolith.view());

        var unknown = role.view();
        assertEquals(Freeze.FROZEN, unknown.freeze(), "the capture state is unknown, so writes are frozen and no proxy is left to confirm");
        assertEquals(List.of(), unknown.proxies());
        assertEquals(List.of(), unknown.warnings());
        store.setCapture(CaptureState.SLEEPING, "test");
        assertEquals(Freeze.NOT_FROZEN, role.view().freeze());
        assertNull(monolith.view());
    }

    @Test
    void aProxyWithUnknownAppliedStateIsNeverAssertedInSyncWithoutDesiredRules() {
        Rig r = sleeping();
        hash.set(null);
        long a = join(r, "a");

        var unknown = r.status().view();
        assertNull(proxy(unknown, "a").applied());
        assertEquals(List.of(Delay.RULES), proxy(unknown, "a").delays(), "it may still enforce old custom rules");
        assertEquals(List.of(Warning.RULES_DIFFER), unknown.warnings());

        report(r, "a", a, 1, version(r), new AppliedState(Mode.BLUE, false, "old", "old-rules"));
        assertEquals(List.of(Warning.RULES_DIFFER), r.status().view().warnings(), "it applies rules that are no longer desired");
        report(r, "a", a, 2, version(r), new AppliedState(Mode.BLUE, false, null, null));
        assertEquals(List.of(), r.status().view().warnings());
        assertEquals(List.of(), proxy(r.status().view(), "a").delays());
    }

    @Test
    void theAppliedStateReadsFromTheWireAndRefusesAMalformedOne() throws Exception {
        assertNull(AppliedState.fromJson(mapper.readTree("null")));
        assertNull(AppliedState.fromJson(mapper.readTree("{}").path("applied")));
        assertEquals(new AppliedState(Mode.GREEN, true, null, null), AppliedState.fromJson(mapper.readTree("{\"mode\":\"GREEN\",\"frozen\":true}")));
        assertEquals(new AppliedState(Mode.BLUE, false, "h", "r"), AppliedState.fromJson(mapper.readTree("{\"mode\":\"BLUE\",\"frozen\":false,\"rulesHash\":\"h\",\"rules\":\"r\"}")));
        for (String bad : List.of("{\"mode\":\"PURPLE\",\"frozen\":true}", "{\"mode\":\"BLUE\"}", "{\"mode\":\"BLUE\",\"frozen\":\"yes\"}",
                "{\"mode\":\"BLUE\",\"frozen\":true,\"rules\":\"r\"}", "{\"mode\":\"BLUE\",\"frozen\":true,\"rulesHash\":5}", "[]")) {
            var node = mapper.readTree(bad);
            assertThrows(IllegalArgumentException.class, () -> AppliedState.fromJson(node), bad);
        }
    }

    @Test
    void warnsOfAnUnacknowledgedFreezeReleaseUntilTheProxyAppliesIt() {
        Rig r = sleeping();
        long a = join(r, "a");
        report(r, "a", a, 1, version(r));
        assertEquals(CaptureBarrier.Kind.PENDING, r.barrier().requestStart("op").kind());
        report(r, "a", a, 2, version(r));
        assertEquals(CaptureBarrier.Kind.RECORDING, r.barrier().evaluate().kind());
        assertEquals(CaptureBarrier.Kind.RELEASED, r.barrier().requestStop("op").kind());

        var released = r.status().view();
        assertEquals(Freeze.NOT_FROZEN, released.freeze());
        assertEquals(List.of("a"), released.releasePending());
        assertEquals(List.of(Delay.FREEZE_RELEASE), proxy(released, "a").delays());
        assertEquals(List.of(Warning.FREEZE_RELEASE_UNACKNOWLEDGED), released.warnings());

        report(r, "a", a, 3, r.store().current().controller().releaseVersion());
        assertEquals(List.of(), r.status().view().warnings());
    }

    @Test
    void showsTheReturnBarrierPerProxyAndKeepsItWhileAProxyHasNotReported() {
        Rig r = draining();
        long a = join(r, "a");
        join(r, "b");
        assertTrue(r.coordination().returnFromDrain(Mode.DRAINING_TO_GREEN, Mode.BLUE, "op", null));
        long returned = version(r);

        var view = r.status().view();
        assertEquals(returned, view.returnBarrier().version());
        assertEquals(List.of("a", "b"), view.returnBarrier().waitingFor());
        assertEquals(List.of(Warning.RULES_DIFFER, Warning.RETURN_UNACKNOWLEDGED), view.warnings());
        assertEquals(List.of(Delay.RETURN, Delay.RULES), proxy(view, "b").delays());

        report(r, "a", a, 1, returned);
        var partial = r.status().view();
        assertEquals(List.of("b"), partial.returnBarrier().waitingFor());
        assertEquals(List.of(), proxy(partial, "a").delays());
        assertEquals(CaptureBarrier.Kind.RETURN_PENDING, sleepingRequest(r));
    }

    private static CaptureBarrier.Kind sleepingRequest(Rig r) {
        r.store().setCapture(CaptureState.RECORDING, "test");
        return r.barrier().requestStop("op").kind();
    }

    @Test
    void showsTheProxiesThatDelayTheClosingStep() {
        Rig r = draining();
        long a = join(r, "a");
        long b = join(r, "b");
        long closing = r.coordination().beginClosing(r.store().current(), CLOCK.instant());
        report(r, "a", a, 1, closing);

        var view = r.status().view();
        assertEquals(List.of(), proxy(view, "a").delays());
        assertEquals(List.of(Delay.CLOSING, Delay.RULES), proxy(view, "b").delays());
        report(r, "b", b, 1, closing);
        assertEquals(List.of(), proxy(r.status().view(), "b").delays());
    }

    @Test
    void aProxyThatLostContactStaysKnownAndBlockingUntilItDepartsOrIsFenced() {
        Rig r = draining();
        long a = join(r, "a");
        assertTrue(r.coordination().returnFromDrain(Mode.DRAINING_TO_GREEN, Mode.BLUE, "op", null));
        report(r, "a", a, 1, version(r));
        assertEquals(Connection.CONNECTED, proxy(r.status().view(), "a").connection());
        assertEquals(0, r.status().view().disconnected());

        nanos.addAndGet(ProxyMembership.CONTACT_TIMEOUT.toNanos() + 1);
        var silent = r.status().view();
        assertEquals(Connection.LOST_CONTACT, proxy(silent, "a").connection());
        assertEquals(ControllerState.MemberState.ACTIVE, proxy(silent, "a").state(), "a timeout is not a fence");
        assertEquals(1, silent.disconnected());
        assertEquals(List.of(Warning.PROXY_LOST_CONTACT), silent.warnings());

        report(r, "a", a, 2, version(r));
        assertEquals(Connection.CONNECTED, proxy(r.status().view(), "a").connection());

        nanos.addAndGet(ProxyMembership.CONTACT_TIMEOUT.toNanos() + 1);
        long registration = r.store().current().controller().members().get("a").registrationCounter();
        assertTrue(r.membership().fence("a", "a-i", registration, "op", true).ok());
        var fenced = r.status().view();
        assertEquals(ControllerState.MemberState.FENCED, proxy(fenced, "a").state());
        assertNull(proxy(fenced, "a").connection(), "a fenced proxy is safely gone, not disconnected");
        assertEquals(0, fenced.disconnected());
    }

    @Test
    void aRestartedControllerShowsKnownProxiesWithoutContactUntilTheyReport() {
        Rig r = sleeping();
        long a = join(r, "a");
        report(r, "a", a, 1, version(r));

        Rig restarted = rig(r.store());
        var view = restarted.status().view();
        assertEquals(Connection.LOST_CONTACT, proxy(view, "a").connection());
        assertNull(proxy(view, "a").appliedVersion(), "applied versions are not persisted");
        assertEquals(1, view.disconnected());
    }
}
