// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ApplyAnswer;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CrossingChange;
import org.keycloak.switchyard.common.MissingReference;
import org.keycloak.switchyard.common.ObligationOutcomes;
import org.keycloak.switchyard.common.ObligationOutcomes.Attempt;
import org.keycloak.switchyard.common.ObligationOutcomes.Failure;
import org.keycloak.switchyard.spi.apply.OutcomeResource.Answer;
import org.keycloak.switchyard.spi.apply.OutcomeResource.Settlement;
import org.keycloak.switchyard.spi.store.DispatchStore.Disposition;

// R-APL-37, R-SPI-113, R-TST-34, R-TST-42: what the controller reports settles at the source before the answer
class OutcomeResourceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long NOW = 1_000_000;
    private static final UUID ATTEMPT = UUID.randomUUID();
    private static final UUID GROUP = UUID.randomUUID();
    private static final UUID OTHER_GROUP = UUID.randomUUID();

    private final List<Settlement> stored = new ArrayList<>();

    @Test
    void aConfirmationAndTheFailuresOfEachGroupSettleInOneCommitBeforeTheAnswer() throws Exception {
        UUID confirmed = UUID.randomUUID();
        Answer answer = handle(new ObligationOutcomes(ClusterName.BLUE, "realm", "epoch-1", List.of(new Attempt(confirmed, null, null),
                new Attempt(ATTEMPT, List.of(new Failure("o1", GROUP, true, "delivery failed", null, null), new Failure("o2", GROUP, false, "no resync", null, null),
                        new Failure("o3", OTHER_GROUP, true, "expired", null, null)), null)), true));

        assertEquals(new Answer(204, null, null), answer);
        assertEquals(List.of(new Settlement(confirmed.toString(), Map.of(), List.of(), List.of(), Map.of()), new Settlement(ATTEMPT.toString(),
                Map.of(GROUP.toString(), Disposition.deadLetter("no resync"), OTHER_GROUP.toString(),
                        Disposition.retry(NOW + OutcomeResource.RETRY_DELAY_MILLIS, "expired")), List.of(), List.of(), Map.of())), stored);
    }

    // R-SPI-122, R-APL-43: a returned batch carries its refusals, a confirmed one the attempts that its items listed
    @Test
    void theRefusalsOfAReturnedBatchAndTheListsOfAConfirmedOneReachTheStore() throws Exception {
        UUID confirmed = UUID.randomUUID();
        CrossingChange crossing = new CrossingChange("o1", List.of("p1"), null, CrossingChange.Reason.SERVING);
        ApplyAnswer.Listing listing = new ApplyAnswer.Listing("o9", List.of(new ApplyAnswer.ListedAttempt(UUID.randomUUID(), List.of("p2"))));
        Answer answer = handle(new ObligationOutcomes(ClusterName.BLUE, "realm", "epoch-1", List.of(new Attempt(confirmed, null, List.of(listing)),
                new Attempt(ATTEMPT, List.of(new Failure("o1", GROUP, true, "crossing change", crossing, null)), null)), true));

        assertEquals(new Answer(204, null, null), answer);
        assertEquals(List.of(new Settlement(confirmed.toString(), Map.of(), List.of(), List.of(listing), Map.of()), new Settlement(ATTEMPT.toString(),
                Map.of(GROUP.toString(), Disposition.retry(NOW + OutcomeResource.RETRY_DELAY_MILLIS, "crossing change")), List.of(crossing), List.of(), Map.of())),
                stored);
        assertTrue(stored.get(1).returned());
    }

    // R-SPI-127: the group whose item names the missing object retries limited, the other groups of the batch as before
    @Test
    void aMissingReferenceRetriesItsGroupWithTheLimitAndNamesTheObject() throws Exception {
        MissingReference missing = new MissingReference(MissingReference.Kind.REALM_ROLE, "admin");
        Answer answer = handle(new ObligationOutcomes(ClusterName.BLUE, "realm", "epoch-1", List.of(new Attempt(ATTEMPT, List.of(
                new Failure("o1", GROUP, true, MissingReference.Refusal.ERROR, null, missing),
                new Failure("o2", GROUP, true, MissingReference.Refusal.ERROR, null, null),
                new Failure("o3", OTHER_GROUP, true, MissingReference.Refusal.ERROR, null, null)), null)), true));

        assertEquals(new Answer(204, null, null), answer);
        assertEquals(List.of(new Settlement(ATTEMPT.toString(), Map.of(GROUP.toString(), Disposition.limited("missing_reference realm_role admin"),
                OTHER_GROUP.toString(), Disposition.retry(NOW + OutcomeResource.RETRY_DELAY_MILLIS, MissingReference.Refusal.ERROR)), List.of(), List.of(),
                Map.of(GROUP.toString(), missing))), stored);
    }

    @Test
    void aFailedCommitAnswers503SoTheControllerKeepsTheOutcome() throws Exception {
        byte[] body = body(new ObligationOutcomes(ClusterName.BLUE, "realm", "epoch-1", List.of(new Attempt(ATTEMPT, null, null)), true));

        Answer answer = OutcomeResource.handle(ClusterName.BLUE, "realm", body, NOW, (epoch, settlements, now) -> {
            throw new IllegalStateException("commit failed");
        }, () -> {
        });

        assertEquals(503, answer.status());
        assertEquals("outcomes_not_stored", answer.error());
    }

    @Test
    void aCallSayingTheQueueAcceptsAgainChecksTheControllerAtOnceAndARefusingOneDoesNot() throws Exception {
        List<Attempt> attempts = List.of(new Attempt(ATTEMPT, null, null));
        AtomicInteger checks = new AtomicInteger();

        OutcomeResource.handle(ClusterName.BLUE, "realm", body(new ObligationOutcomes(ClusterName.BLUE, "realm", "epoch-1", attempts, false)), NOW,
                this::store, checks::incrementAndGet);
        assertEquals(0, checks.get());

        OutcomeResource.handle(ClusterName.BLUE, "realm", body(new ObligationOutcomes(ClusterName.BLUE, "realm", "epoch-1", attempts, true)), NOW,
                this::store, checks::incrementAndGet);
        assertEquals(1, checks.get());
    }

    @Test
    void outcomesForAnotherSourceOrRealmOrWithoutTheirKeysAreRefusedAndSettleNothing() throws Exception {
        List<Attempt> attempts = List.of(new Attempt(ATTEMPT, null, null));
        assertInvalid(handle(new ObligationOutcomes(ClusterName.GREEN, "realm", "epoch-1", attempts, true)), "source GREEN");
        assertInvalid(handle(new ObligationOutcomes(ClusterName.BLUE, "other", "epoch-1", attempts, true)), "realm other");
        assertInvalid(handle(new ObligationOutcomes(ClusterName.BLUE, "realm", " ", attempts, true)), "recordingEpoch");
        assertInvalid(handle(new ObligationOutcomes(ClusterName.BLUE, "realm", "epoch-1", List.of(new Attempt(null, null, null)), true)), "attemptId");
        assertInvalid(handle(new ObligationOutcomes(ClusterName.BLUE, "realm", "epoch-1", List.of(new Attempt(ATTEMPT,
                List.of(new Failure("o1", null, false, "expired", null, null)), null)), true)), "groupId");
        assertInvalid(OutcomeResource.handle(ClusterName.BLUE, "realm", "{".getBytes(StandardCharsets.UTF_8), NOW, this::store, () -> {
        }), "not valid JSON");
        assertTrue(stored.isEmpty());
    }

    private static void assertInvalid(Answer answer, String reason) {
        assertEquals(400, answer.status());
        assertTrue(answer.reason().contains(reason), answer.reason());
    }

    private Answer handle(ObligationOutcomes outcomes) throws Exception {
        return OutcomeResource.handle(ClusterName.BLUE, "realm", body(outcomes), NOW, this::store, () -> {
        });
    }

    private int store(String epoch, List<Settlement> settlements, long now) {
        assertEquals("epoch-1", epoch);
        assertEquals(NOW, now);
        stored.addAll(settlements);
        return settlements.size();
    }

    private static byte[] body(ObligationOutcomes outcomes) throws Exception {
        return MAPPER.writeValueAsBytes(outcomes);
    }
}
