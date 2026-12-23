// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import java.util.UUID;
import java.util.function.Supplier;

import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.CutPage;
import org.keycloak.switchyard.common.CutTaken;

/**
 * The staged routes of fixed source cuts (R-PRX-156, R-PRX-159, D-359), apart from HTTP: validates the request, reads the outbox in a
 * transaction of its own and answers 503 when it cannot, so a check never mistakes a failed read for an empty outbox (R-SPI-93).
 */
final class CutResource {

    static final int MAX_PAGE = 1000;
    private static final Logger LOG = Logger.getLogger(CutResource.class);

    private CutResource() {
    }

    /** What the route answers: a body for 200 and 409 with a cut, nothing for 204, an error otherwise. */
    record Answer(int status, Object body, String error, String reason) {

        static Answer of(int status, Object body) {
            return new Answer(status, body, null, null);
        }

        static Answer error(int status, String error, String reason) {
            return new Answer(status, null, error, reason);
        }
    }

    /** The outbox, each call in a transaction of its own. */
    interface Store {
        CutTaken take(String epoch, String cutId);

        CutPage page(String cutId, String incarnation, String after, int limit);

        boolean close(String cutId, boolean complete);
    }

    static Answer take(String epoch, Store store) {
        if (epoch == null || epoch.isBlank()) {
            return Answer.error(400, "invalid_request", "the epoch is missing");
        }
        return reading("take a cut", () -> {
            CutTaken taken = store.take(epoch, UUID.randomUUID().toString());
            return Answer.of(taken.taken() ? 200 : 409, taken);
        });
    }

    static Answer page(String cutId, String incarnation, String after, Integer limit, Store store) {
        if (incarnation == null || incarnation.isBlank() || (limit != null && (limit < 1 || limit > MAX_PAGE))) {
            return Answer.error(400, "invalid_request", "the incarnation is missing or the limit is not between 1 and " + MAX_PAGE);
        }
        int size = limit == null ? MAX_PAGE : limit;
        return reading("check a cut", () -> Answer.of(200, store.page(cutId, incarnation, after, size)));
    }

    static Answer close(String cutId, String outcome, Store store) {
        if (!"complete".equals(outcome) && !"invalidate".equals(outcome)) {
            return Answer.error(400, "invalid_request", "the outcome is not complete or invalidate");
        }
        return reading("close a cut", () -> store.close(cutId, "complete".equals(outcome)) ? Answer.of(204, null)
                : Answer.error(409, "cut_closed", "the cut is not open"));
    }

    private static Answer reading(String what, Supplier<Answer> work) {
        try {
            return work.get();
        } catch (RuntimeException e) {
            LOG.warnf("Cannot %s: %s", what, e.toString());
            return Answer.error(503, "outbox_unavailable", "cannot read the outbox");
        }
    }
}
