// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.common.ClusterName.BLUE;
import static org.keycloak.switchyard.common.ClusterName.GREEN;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.RoutingDecision;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.routing.RouteRecovery.Action;
import org.keycloak.switchyard.proxy.routing.RouteRecovery.Verdict;
import org.keycloak.switchyard.proxy.state.DecisionRecord;
import org.keycloak.switchyard.proxy.state.StateStore;

/** The controller's recovery of the authoritative route at each crash point of R-TST-39. */
class RouteRecoveryTest {

    private static final long NOW = 1_000_000L;

    private static CaptureRecord recording(long generation, ClusterName destination, String epoch, String marker, ClusterName activeSource) {
        return new CaptureRecord(CaptureState.RECORDING, NOW, CaptureRoute.PROXY, generation, destination, epoch, marker, null, activeSource, null, null,
                null);
    }

    private static CaptureRecord sleeping(long generation, ClusterName destination) {
        return new CaptureRecord(CaptureState.SLEEPING, NOW, CaptureRoute.PROXY, generation, destination, null, null);
    }

    private static CaptureRecord draining(long generation, ClusterName to, String epoch, long deadline) {
        return new CaptureRecord(CaptureState.RECORDING, NOW, CaptureRoute.PROXY, generation, to, epoch, "m", true, to.peer(), "DRAINING", to.peer(),
                deadline);
    }

    private static Map<ClusterName, Optional<CaptureRecord>> reads(Optional<CaptureRecord> blue, Optional<CaptureRecord> green) {
        Map<ClusterName, Optional<CaptureRecord>> reads = new HashMap<>();
        if (blue != null) {
            reads.put(BLUE, blue);
        }
        if (green != null) {
            reads.put(GREEN, green);
        }
        return reads;
    }

    private static Verdict recover(Optional<CaptureRecord> blue, Optional<CaptureRecord> green) {
        return RouteRecovery.recover(null, null, reads(blue, green), BLUE, NOW);
    }

    // R-PRX-28: an intact file restores its settled decision without asking the clusters
    @Test
    void anIntactFileRestoresItsCommittedDecision() {
        var decision = new RoutingDecision(4, GREEN, CaptureState.RECORDING, CaptureRoute.PROXY, "e", null, null, null);
        var verdict = RouteRecovery.recover(new DecisionRecord(decision, GREEN, 4, null), null, Map.of(), BLUE, NOW);
        assertEquals(Action.RESTORE, verdict.action());
        assertEquals(decision, verdict.decision());
    }

    // R-PRX-158: a commit whose answer was lost is resolved by reading its site, never by resuming the proposal
    @Test
    void aFileWithAProposalResolvesItBeforeRouting() {
        var proposed = new RoutingDecision(5, GREEN, CaptureState.RECORDING, CaptureRoute.PROXY, "e", "DRAINING", BLUE, NOW + 60_000);
        var file = DecisionRecord.EMPTY.propose(new DecisionRecord.Proposal("op", DecisionRecord.Kind.DRAIN, proposed, GREEN));
        var verdict = RouteRecovery.recover(file, null, Map.of(), BLUE, NOW);
        assertEquals(Action.RESOLVE, verdict.action());
        assertFalse(verdict.proxyReady(false), "no new proxy serves before the resolution");
        assertTrue(verdict.proxyReady(true), "an established proxy keeps its last route");
    }

    // a file from the release before decisions: its route is committed once while Switchyard sleeps
    @Test
    void aFileWithoutDecisionsInitializesItsRouteOnlyWhileSleeping() {
        var asleep = new StateStore.State(Mode.GREEN, CaptureState.SLEEPING, Instant.EPOCH, "test");
        var verdict = RouteRecovery.recover(DecisionRecord.EMPTY, asleep, Map.of(), BLUE, NOW);
        assertEquals(Action.INITIALIZE, verdict.action());
        assertEquals(GREEN, verdict.decision().destination());

        var recordingFile = new StateStore.State(Mode.BLUE, CaptureState.RECORDING, Instant.EPOCH, "test");
        assertEquals(Action.UNREADY, RouteRecovery.recover(DecisionRecord.EMPTY, recordingFile, Map.of(), BLUE, NOW).action());
    }

    // A-98: only the original source's empty database proves first use
    @Test
    void firstUseNeedsTheOriginalSource() {
        assertEquals(Action.FIRST_USE, recover(Optional.empty(), Optional.empty()).action());
        assertEquals(Action.FIRST_USE, recover(Optional.empty(), null).action(), "the replacement may not be installed yet");
        assertEquals(Action.UNREADY, recover(null, Optional.empty()).action(), "an empty replacement proves nothing");
        assertEquals(Action.UNREADY, recover(null, null).action());
    }

    // missing controller state before cloning: the original's own wake stands
    @Test
    void aMissingFileBeforeCloningAdoptsTheOriginalsWake() {
        var verdict = recover(Optional.of(recording(2, BLUE, "e1", null, BLUE)), null);
        assertEquals(Action.ADOPT, verdict.action());
        assertEquals("e1", verdict.decision().recordingEpoch());
    }

    // missing controller state during entry: the cloned original alone cannot rule out a later decision on the replacement
    @Test
    void aMissingFileAfterCloningWaitsForBothClusters() {
        assertEquals(Action.UNREADY, recover(Optional.of(recording(2, BLUE, "e1", "m", BLUE)), null).action());
        var verdict = recover(Optional.of(recording(2, BLUE, "e1", "m", BLUE)), Optional.empty());
        assertEquals(Action.ADOPT, verdict.action());
        assertEquals(2, verdict.decision().generation());
    }

    // after the drain commit but before publication: the drain resumes at its original deadline
    @Test
    void aCommittedDrainResumesAtItsDeadline() {
        var verdict = recover(Optional.of(recording(2, BLUE, "e1", "m", BLUE)), Optional.of(draining(3, GREEN, "e1", NOW + 30_000)));
        assertEquals(Action.ADOPT, verdict.action());
        assertEquals(GREEN, verdict.decision().destination());
        assertEquals(NOW + 30_000, verdict.decision().drainDeadline());
        assertFalse(verdict.drainExpired());
        assertTrue(verdict.sleeps().isEmpty(), "no conditional sleep while a drain runs");
    }

    @Test
    void anExpiredDrainIsFlagged() {
        var verdict = recover(Optional.of(recording(2, BLUE, "e1", "m", BLUE)), Optional.of(draining(3, GREEN, "e1", NOW)));
        assertTrue(verdict.drainExpired());
    }

    // after rollback: the highest generation wins, wherever it is stored
    @Test
    void afterARollbackTheHighestGenerationWins() {
        var verdict = recover(Optional.of(recording(5, BLUE, "e1", "m", BLUE)), Optional.of(recording(4, GREEN, "e1", "m", BLUE)));
        assertEquals(Action.ADOPT, verdict.action());
        assertEquals(BLUE, verdict.decision().destination());
        assertTrue(verdict.sleeps().isEmpty(), "the peer records the same epoch");
    }

    // R-PRX-160: while both clusters sleep, either one's sleeping record that names itself carries the route
    @Test
    void whileBothSleepEitherClusterCarriesTheRoute() {
        assertEquals(GREEN, recover(Optional.of(sleeping(7, GREEN)), Optional.of(sleeping(7, GREEN))).decision().destination());
        var greenOnly = recover(null, Optional.of(sleeping(7, GREEN)));
        assertEquals(Action.ADOPT, greenOnly.action());
        assertEquals(GREEN, greenOnly.decision().destination());
        assertEquals(Action.UNREADY, recover(null, Optional.of(sleeping(7, BLUE))).action(), "a copy names the other cluster");
    }

    @Test
    void anEqualGenerationWithDifferentRoutingIsAConflict() {
        var verdict = recover(Optional.of(recording(3, BLUE, "e1", "m", BLUE)), Optional.of(recording(3, GREEN, "e1", "m", BLUE)));
        assertEquals(Action.UNREADY, verdict.action());
        assertFalse(verdict.proxyReady(false));
        assertTrue(verdict.proxyReady(true));
        assertEquals(Action.UNREADY, recover(Optional.of(recording(3, BLUE, "e1", "m", BLUE)), Optional.of(recording(3, BLUE, "e2", "m", BLUE))).action(),
                "two recording epochs at one generation");
    }

    @Test
    void aCopyThatLeftTheStandbySleepingIsNoConflict() {
        var verdict = recover(Optional.of(sleeping(3, GREEN)), Optional.of(recording(3, GREEN, "e1", "m", BLUE)));
        assertEquals(Action.ADOPT, verdict.action());
        assertEquals(CaptureState.RECORDING, verdict.decision().captureState());
    }

    // R-CAP-32: a returning cluster that still records an ended epoch is put to sleep at the authoritative generation
    @Test
    void anObsoletePeerIsPutToSleepConditionally() {
        var verdict = recover(Optional.of(recording(9, BLUE, "e2", "m", BLUE)), Optional.of(recording(4, GREEN, "e1", "m", BLUE)));
        assertEquals(List.of(GREEN), verdict.sleeps().stream().map(RouteRecovery.ConditionalSleep::cluster).toList());
        var sleep = verdict.sleeps().get(0).decision();
        assertEquals(9, sleep.generation());
        assertEquals(BLUE, sleep.destination());
        assertEquals(CaptureState.SLEEPING, sleep.captureState());
        assertEquals("e1", sleep.endedEpoch());
        assertNull(sleep.recordingEpoch());

        var asleep = recover(Optional.of(sleeping(9, BLUE)), Optional.of(recording(8, GREEN, "e1", "m", BLUE)));
        assertEquals("e1", asleep.sleeps().get(0).decision().endedEpoch(), "a sleep ends every epoch");
    }
}
