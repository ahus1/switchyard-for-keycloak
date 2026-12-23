// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ObligationCounts;

class ObligationCounterTest {

    private final UUID incarnation = UUID.randomUUID();
    private final ObligationCounter counter = new ObligationCounter(incarnation);

    // R-STA-45: a confirmation of an earlier epoch that arrives late never counts as progress of the next
    @Test
    void countsPerEpochAndForgetsEveryOtherEpochOnceReported() {
        counter.committed("e1", 3);
        counter.confirmed("e1", 2);
        counter.committed("e2", 1);
        counter.confirmed(null, 5);

        assertEquals(new ObligationCounts(incarnation, "e2", 1, 0), counter.counts("e2"));
        counter.confirmed("e1", 1);
        assertEquals(new ObligationCounts(incarnation, "e1", 0, 1), counter.counts("e1"), "the counts of e1 were forgotten");
        assertNull(counter.counts(null), "a sleeping node reports none");
    }
}
