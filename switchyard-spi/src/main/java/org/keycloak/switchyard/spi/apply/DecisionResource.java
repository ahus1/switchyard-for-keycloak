// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import java.io.IOException;
import java.util.Locale;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.keycloak.switchyard.common.DecisionAnswer;
import org.keycloak.switchyard.common.RoutingDecision;
import org.keycloak.switchyard.spi.store.StateStore;

/**
 * Commits or copies the controller's routing decision in this cluster's database before the controller publishes it (R-PRX-157), and reads the
 * stored decision fresh, so an uncertain commit can be resolved (R-PRX-161). The commit is stored in a transaction of its own that ends before
 * the answer. Staged until T-432.
 */
final class DecisionResource {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Stores the decision in a transaction of its own and returns only after it committed. */
    @FunctionalInterface
    interface Store {
        StateStore.Result commit(RoutingDecision decision, StateStore.Site site);
    }

    /** The status with a {@link DecisionAnswer}, or with an error and its reason. */
    record Answer(int status, DecisionAnswer answer, String error, String reason) {

        static Answer invalid(String reason) {
            return new Answer(400, null, "invalid_request", reason);
        }
    }

    private DecisionResource() {
    }

    /** A stored decision answers 200 and a refused one 409, each with the decision the cluster holds afterwards. */
    static Answer commit(String site, byte[] body, Store store) {
        StateStore.Site parsed;
        try {
            parsed = StateStore.Site.valueOf(site == null ? "" : site.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return Answer.invalid("the site must be commit or copy");
        }
        RoutingDecision decision;
        try {
            decision = MAPPER.readValue(body, RoutingDecision.class);
        } catch (IOException | RuntimeException e) {
            return Answer.invalid("the body is not valid JSON for a routing decision");
        }
        if (decision == null) {
            return Answer.invalid("the body must be a routing decision");
        }
        StateStore.Result result;
        try {
            result = store.commit(decision, parsed);
        } catch (IllegalArgumentException e) {
            return Answer.invalid(e.getMessage());
        }
        return new Answer(result.outcome().stored() ? 200 : 409, new DecisionAnswer(result.outcome(), result.state()), null, null);
    }
}
