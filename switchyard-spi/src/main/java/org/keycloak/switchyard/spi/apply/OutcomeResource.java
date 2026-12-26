// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.ApplyAnswer;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CrossingChange;
import org.keycloak.switchyard.common.ObligationOutcomes;
import org.keycloak.switchyard.spi.store.DispatchStore.Disposition;

/**
 * Settles the outcomes of delivered batches that the controller reports to their source node (R-APL-37, R-SPI-113, D-376).
 * Every attempt of the body settles in one transaction that commits before the answer, so the controller keeps an outcome until it is stored.
 * A stale or repeated outcome settles nothing and is still acknowledged, as the store has nothing left to change for it.
 */
final class OutcomeResource {

    private static final Logger LOG = Logger.getLogger(OutcomeResource.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** The delay before a group that the controller reports as retryable is sent again. */
    static final long RETRY_DELAY_MILLIS = 100;

    /**
     * One attempt to settle: the failed groups of its batch, keyed by group, and nothing for a confirmed batch; the refusals of a batch that the
     * other cluster returned (R-SPI-122), and the attempts that the confirmation of its items listed (R-APL-43).
     */
    record Settlement(String attemptId, Map<String, Disposition> failures, List<CrossingChange> crossing, List<ApplyAnswer.Listing> listed) {

        Settlement {
            crossing = List.copyOf(crossing);
            listed = List.copyOf(listed);
        }

        boolean returned() {
            return !crossing.isEmpty();
        }
    }

    /** Settles the attempts of an epoch in one transaction and returns only after it committed; throws if it did not. */
    @FunctionalInterface
    interface Store {
        int settle(String epoch, List<Settlement> settlements, long now);
    }

    private OutcomeResource() {
    }

    static Answer handle(ClusterName local, String realm, byte[] body, long now, Store store) {
        ObligationOutcomes outcomes;
        try {
            outcomes = MAPPER.readValue(body, ObligationOutcomes.class);
        } catch (IOException | RuntimeException e) {
            return Answer.invalid("the body is not valid JSON for the outcomes");
        }
        if (outcomes == null || outcomes.source() == null || isBlank(outcomes.recordingEpoch()) || outcomes.attempts() == null) {
            return Answer.invalid("the outcomes must name the source, recordingEpoch and attempts");
        }
        if (outcomes.source() != local) {
            return Answer.invalid("the outcomes are for source " + outcomes.source() + ", this node captures for " + local);
        }
        if (!realm.equals(outcomes.realm())) {
            return Answer.invalid("the outcomes are for realm " + outcomes.realm());
        }
        List<Settlement> settlements = new ArrayList<>(outcomes.attempts().size());
        for (ObligationOutcomes.Attempt attempt : outcomes.attempts()) {
            if (attempt == null || attempt.attemptId() == null) {
                return Answer.invalid("every attempt must name its attemptId");
            }
            Map<String, Disposition> failures = new HashMap<>();
            List<CrossingChange> crossing = new ArrayList<>();
            for (ObligationOutcomes.Failure failure : attempt.failures()) {
                if (failure == null || failure.groupId() == null || isBlank(failure.reason())) {
                    return Answer.invalid("every failure must name its groupId and reason");
                }
                Disposition disposition = failure.retry() ? Disposition.retry(now + RETRY_DELAY_MILLIS, failure.reason())
                        : Disposition.deadLetter(failure.reason());
                // the worst failure of a group settles it: a dead letter over a retry, the latest retry over an earlier one
                failures.merge(failure.groupId().toString(), disposition, OutcomeResource::worse);
                if (failure.crossing() != null) {
                    crossing.add(failure.crossing());
                }
            }
            settlements.add(new Settlement(attempt.attemptId().toString(), Map.copyOf(failures), crossing, attempt.listed()));
        }
        try {
            store.settle(outcomes.recordingEpoch(), settlements, now);
        } catch (RuntimeException e) {
            LOG.warnf("Cannot store the outcomes of %d attempts for realm %s in epoch %s; the controller reports them again: %s", settlements.size(),
                    realm, outcomes.recordingEpoch(), e.toString());
            return new Answer(503, "outcomes_not_stored", "the outcomes could not be stored");
        }
        return new Answer(204, null, null);
    }

    private static Disposition worse(Disposition a, Disposition b) {
        if (a.kind() != b.kind()) {
            return a.kind() == Disposition.Kind.DEAD_LETTER ? a : b;
        }
        return b.dueAt() > a.dueAt() ? b : a;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** The status of the answer, with the error and reason of a refusal. */
    record Answer(int status, String error, String reason) {

        static Answer invalid(String reason) {
            return new Answer(400, "invalid_request", reason);
        }
    }
}
