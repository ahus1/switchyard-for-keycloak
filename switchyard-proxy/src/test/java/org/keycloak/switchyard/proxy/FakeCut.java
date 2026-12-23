// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.json.Json;
import org.keycloak.switchyard.common.CutPage;
import org.keycloak.switchyard.common.CutTaken;

/** The cut route of a fake cluster's extension (R-PRX-156): takes empty cuts that are clear unless a test sets blockers or a refusal. */
public final class FakeCut {

    public static final String PATH = "/realms/master/switchyard/cut";

    /** The blockers every page answers with. */
    public volatile List<CutPage.Blocker> blockers = List.of();
    /** The refusal of a take, or null to take the cut. */
    public volatile CutTaken.Refusal refusal;
    public final AtomicInteger takes = new AtomicInteger();
    public final AtomicInteger completed = new AtomicInteger();
    public final AtomicInteger invalidated = new AtomicInteger();

    /** A blocker that the controller has not accepted. */
    public static CutPage.Blocker pending(String obligationId) {
        return new CutPage.Blocker(obligationId, "group-" + obligationId, "test", CutPage.State.PENDING, null, null, null);
    }

    /** Answers the request if it is for the cut route. */
    public boolean handle(HttpServerRequest request) {
        if (!request.path().startsWith(PATH)) {
            return false;
        }
        var response = request.response().putHeader("Content-Type", "application/json");
        boolean post = request.method().name().equals("POST");
        if (request.path().equals(PATH) && post) {
            takes.incrementAndGet();
            CutTaken.Refusal refused = refusal;
            response.setStatusCode(refused == null ? 200 : 409)
                    .end(Json.encode(refused == null ? new CutTaken(UUID.randomUUID().toString(), (long) blockers.size(), null, null)
                            : new CutTaken(null, 0L, null, refused)));
        } else if (post) {
            ("complete".equals(request.getParam("outcome")) ? completed : invalidated).incrementAndGet();
            response.setStatusCode(204).end();
        } else {
            response.end(Json.encode(new CutPage(true, blockers, null)));
        }
        return true;
    }

    public void reset() {
        blockers = List.of();
        refusal = null;
        takes.set(0);
        completed.set(0);
        invalidated.set(0);
    }
}
