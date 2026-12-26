// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;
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
                new Attempt(ATTEMPT, List.of(new Failure("o1", GROUP, true, "delivery failed", null), new Failure("o2", GROUP, false, "no resync", null),
                        new Failure("o3", OTHER_GROUP, true, "expired", null)), null))));

        assertEquals(new Answer(204, null, null), answer);
        assertEquals(List.of(new Settlement(confirmed.toString(), Map.of()), new Settlement(ATTEMPT.toString(),
                Map.of(GROUP.toString(), Disposition.deadLetter("no resync"), OTHER_GROUP.toString(),
                        Disposition.retry(NOW + OutcomeResource.RETRY_DELAY_MILLIS, "expired")))), stored);
    }

    @Test
    void aFailedCommitAnswers503SoTheControllerKeepsTheOutcome() throws Exception {
        byte[] body = body(new ObligationOutcomes(ClusterName.BLUE, "realm", "epoch-1", List.of(new Attempt(ATTEMPT, null, null))));

        Answer answer = OutcomeResource.handle(ClusterName.BLUE, "realm", body, NOW, (epoch, settlements, now) -> {
            throw new IllegalStateException("commit failed");
        });

        assertEquals(503, answer.status());
        assertEquals("outcomes_not_stored", answer.error());
    }

    @Test
    void outcomesForAnotherSourceOrRealmOrWithoutTheirKeysAreRefusedAndSettleNothing() throws Exception {
        List<Attempt> attempts = List.of(new Attempt(ATTEMPT, null, null));
        assertInvalid(handle(new ObligationOutcomes(ClusterName.GREEN, "realm", "epoch-1", attempts)), "source GREEN");
        assertInvalid(handle(new ObligationOutcomes(ClusterName.BLUE, "other", "epoch-1", attempts)), "realm other");
        assertInvalid(handle(new ObligationOutcomes(ClusterName.BLUE, "realm", " ", attempts)), "recordingEpoch");
        assertInvalid(handle(new ObligationOutcomes(ClusterName.BLUE, "realm", "epoch-1", List.of(new Attempt(null, null, null)))), "attemptId");
        assertInvalid(handle(new ObligationOutcomes(ClusterName.BLUE, "realm", "epoch-1", List.of(new Attempt(ATTEMPT,
                List.of(new Failure("o1", null, false, "expired", null)), null)))), "groupId");
        assertInvalid(OutcomeResource.handle(ClusterName.BLUE, "realm", "{".getBytes(StandardCharsets.UTF_8), NOW, this::store), "not valid JSON");
        assertTrue(stored.isEmpty());
    }

    private static void assertInvalid(Answer answer, String reason) {
        assertEquals(400, answer.status());
        assertTrue(answer.reason().contains(reason), answer.reason());
    }

    private Answer handle(ObligationOutcomes outcomes) throws Exception {
        return OutcomeResource.handle(ClusterName.BLUE, "realm", body(outcomes), NOW, this::store);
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
