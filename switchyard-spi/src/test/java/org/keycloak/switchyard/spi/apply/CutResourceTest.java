// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CutPage;
import org.keycloak.switchyard.common.CutTaken;
import org.keycloak.switchyard.spi.apply.CutResource.Answer;

class CutResourceTest {

    private static final CutResource.Store FAILING = new CutResource.Store() {
        @Override
        public CutTaken take(String epoch, String cutId, Long maxBacklog) {
            throw new IllegalStateException("database unavailable");
        }

        @Override
        public CutPage page(String cutId, String incarnation, String after, int limit) {
            throw new IllegalStateException("database unavailable");
        }

        @Override
        public boolean close(String cutId, boolean complete) {
            throw new IllegalStateException("database unavailable");
        }
    };

    @Test
    void everyRouteAnswersUnavailableWhenItCannotReadTheOutbox() {
        Answer unavailable = Answer.error(503, "outbox_unavailable", "cannot read the outbox");

        assertEquals(unavailable, CutResource.take("epoch-1", null, FAILING));
        assertEquals(unavailable, CutResource.page("cut-1", "queue-1", null, null, FAILING));
        assertEquals(unavailable, CutResource.page("cut-1", null, null, null, FAILING), "the cluster that is not serving pages without a queue");
        assertEquals(unavailable, CutResource.close("cut-1", "complete", FAILING));
    }

    @Test
    void refusesARequestItCannotServeBeforeReadingTheOutbox() {
        assertEquals(400, CutResource.take(" ", null, FAILING).status());
        assertEquals(400, CutResource.take("epoch-1", -1L, FAILING).status());
        assertEquals(400, CutResource.page("cut-1", "queue-1", null, CutResource.MAX_PAGE + 1, FAILING).status());
        assertEquals(400, CutResource.close("cut-1", "abandon", FAILING).status());
    }

    @Test
    void answersARefusedTakeAndAClosedCutWithAConflict() {
        CutResource.Store store = new CutResource.Store() {
            @Override
            public CutTaken take(String epoch, String cutId, Long maxBacklog) {
                return new CutTaken(null, 120_000L, null, CutTaken.Refusal.BACKLOG);
            }

            @Override
            public CutPage page(String cutId, String incarnation, String after, int limit) {
                assertEquals(CutResource.MAX_PAGE, limit);
                return new CutPage(true, List.of(), null);
            }

            @Override
            public boolean close(String cutId, boolean complete) {
                return false;
            }
        };

        assertEquals(409, CutResource.take("epoch-1", 100_000L, store).status());
        assertEquals(Answer.of(200, new CutPage(true, List.of(), null)), CutResource.page("cut-1", "queue-1", null, null, store));
        assertEquals(409, CutResource.close("cut-1", "invalidate", store).status());
    }
}
