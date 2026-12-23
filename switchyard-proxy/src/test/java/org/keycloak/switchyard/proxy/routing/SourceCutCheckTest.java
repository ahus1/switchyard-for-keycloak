// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CutPage;
import org.keycloak.switchyard.common.CutPage.Blocker;
import org.keycloak.switchyard.common.CutPage.State;
import org.keycloak.switchyard.proxy.routing.SourceCutCheck.Admissions;
import org.keycloak.switchyard.proxy.routing.SourceCutCheck.Outcome;
import org.keycloak.switchyard.proxy.routing.SourceCutCheck.Pages;
import org.keycloak.switchyard.proxy.routing.SourceCutCheck.Result;

class SourceCutCheckTest {

    private static final ClusterName SOURCE = ClusterName.BLUE;
    private static final String EPOCH = "epoch-1";
    private static final UUID ADMITTED = UUID.randomUUID();
    private static final Admissions LEDGER = (source, realm, epoch, attempt, obligation) -> source == SOURCE && EPOCH.equals(epoch)
            && ADMITTED.equals(attempt) && Set.of("o-1", "o-3").contains(obligation);

    @Test
    void aLostQueuedReplyJoinsTheWaitAndTheWalkStillFindsAnUnsentBlockerBehindIt() {
        Blocker lost = blocker("o-1", State.IN_FLIGHT, ADMITTED);
        Blocker unsent = blocker("o-2", State.PENDING, null);

        Result result = walk(pages(Map.of("", new CutPage(true, List.of(lost), "o-1"), "o-1", new CutPage(true, List.of(unsent), null))), 10);

        assertEquals(new Result(Outcome.BLOCKED, List.of(lost), unsent, null), result);
    }

    @Test
    void joinsEveryAdmittedAttemptAcrossPagesWhenNothingElseIsOutstanding() {
        Blocker first = blocker("o-1", State.IN_FLIGHT, ADMITTED);
        Blocker second = blocker("o-3", State.IN_FLIGHT, ADMITTED);

        Result result = walk(pages(Map.of("", new CutPage(true, List.of(first), "o-1"), "o-1", new CutPage(true, List.of(second), null))), 10);

        assertEquals(new Result(Outcome.CLEAR, List.of(first, second), null, null), result);
        assertEquals(new Result(Outcome.CLEAR, List.of(), null, null), walk(pages(Map.of("", new CutPage(true, List.of(), null))), 10));
    }

    @Test
    void neverExcusesADeadLetterAnotherQueueAnotherAttemptOrAnUnadmittedObligation() {
        for (Blocker blocker : List.of(new Blocker("o-1", "g", "realm", State.DEAD_LETTER, ADMITTED.toString(), null, "refused"),
                new Blocker("o-1", "g", "realm", State.QUEUED, ADMITTED.toString(), "queue-0", null), blocker("o-1", State.RESERVED, ADMITTED),
                blocker("o-1", State.IN_FLIGHT, UUID.randomUUID()), blocker("o-2", State.IN_FLIGHT, ADMITTED),
                new Blocker("o-1", "g", "realm", State.IN_FLIGHT, "not-a-uuid", null, null))) {
            Result result = walk(pages(Map.of("", new CutPage(true, List.of(blocker), null))), 10);

            assertEquals(new Result(Outcome.BLOCKED, List.of(), blocker, null), result, blocker.toString());
        }
    }

    @Test
    void aClosedCutAFailedReadOrAnOverlongWalkIsNeverClear() {
        assertEquals(Outcome.INVALID, walk(pages(Map.of("", new CutPage(false, List.of(), null))), 10).outcome());
        assertEquals(Outcome.UNAVAILABLE, walk(after -> CompletableFuture.failedFuture(new IllegalStateException("503")), 10).outcome());
        assertEquals(Outcome.UNAVAILABLE, walk(after -> {
            throw new IllegalStateException("refused");
        }, 10).outcome());
        Blocker joined = blocker("o-1", State.IN_FLIGHT, ADMITTED);
        assertEquals(Outcome.INCOMPLETE, walk(pages(Map.of("", new CutPage(true, List.of(joined), "o-1"))), 1).outcome());
    }

    private static Result walk(Pages pages, int maxPages) {
        return SourceCutCheck.walk(SOURCE, EPOCH, pages, LEDGER, maxPages).toCompletableFuture().join();
    }

    private static Pages pages(Map<String, CutPage> byCursor) {
        return after -> CompletableFuture.completedFuture(byCursor.get(after == null ? "" : after));
    }

    private static Blocker blocker(String obligationId, State state, UUID attempt) {
        return new Blocker(obligationId, "g-" + obligationId, "realm", state, attempt == null ? null : attempt.toString(), null, null);
    }
}
