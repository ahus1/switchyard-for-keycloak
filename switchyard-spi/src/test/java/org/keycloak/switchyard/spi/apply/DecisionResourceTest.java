// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DecisionAnswer.Outcome;
import org.keycloak.switchyard.common.RoutingDecision;
import org.keycloak.switchyard.spi.store.StateStore;

class DecisionResourceTest {

    private static final byte[] SLEEPING = "{\"generation\":3,\"destination\":\"BLUE\",\"captureState\":\"SLEEPING\",\"route\":\"proxy\"}"
            .getBytes(StandardCharsets.UTF_8);
    private static final CaptureRecord HELD = new CaptureRecord(CaptureState.SLEEPING, 1L, CaptureRoute.PROXY, 4L, ClusterName.GREEN, null, null, null,
            null, null, null, null);

    @Test
    void aStoredDecisionAnswersOkAndARefusedOneConflictWithTheHeldState() {
        List<StateStore.Site> sites = new ArrayList<>();
        List<RoutingDecision> decisions = new ArrayList<>();

        var stored = DecisionResource.commit("copy", SLEEPING, (decision, site) -> {
            sites.add(site);
            decisions.add(decision);
            return new StateStore.Result(Outcome.IDENTICAL, HELD);
        });
        var refused = DecisionResource.commit("commit", SLEEPING, (decision, site) -> new StateStore.Result(Outcome.STALE, HELD));

        assertEquals(200, stored.status());
        assertEquals(Outcome.IDENTICAL, stored.answer().outcome());
        assertEquals(List.of(StateStore.Site.COPY), sites);
        assertEquals(3, decisions.getFirst().generation());
        assertEquals(ClusterName.BLUE, decisions.getFirst().destination());
        assertEquals(409, refused.status());
        assertEquals(HELD, refused.answer().state());
    }

    @Test
    void anUnknownSiteAMalformedBodyOrAnInvalidDecisionIsABadRequest() {
        StateStore.Result unused = new StateStore.Result(Outcome.COMMITTED, HELD);

        var site = DecisionResource.commit("elsewhere", SLEEPING, (d, s) -> unused);
        var body = DecisionResource.commit("commit", "{".getBytes(StandardCharsets.UTF_8), (d, s) -> unused);
        var invalid = DecisionResource.commit("commit", SLEEPING, (d, s) -> {
            throw new IllegalArgumentException("A recording decision needs an epoch");
        });

        assertEquals(400, site.status());
        assertEquals(400, body.status());
        assertEquals(400, invalid.status());
        assertEquals("A recording decision needs an epoch", invalid.reason());
        assertNull(invalid.answer());
    }
}
