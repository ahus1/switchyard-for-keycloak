// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.TestClock;

/** The rates of the accepted and the delivered batches (R-STA-52, D-401). */
class RatesTest {

    private static final ClusterName GREEN = ClusterName.GREEN;

    private final TestClock clock = new TestClock();
    private final Rates rates = new Rates(clock, target -> 60_000);

    @Test
    void theRatesAreUnknownUntilTheCountersWereReadTwice() {
        assertTrue(rates.accepted(GREEN).isEmpty());
        rates.sample(GREEN, 5, 5);
        assertTrue(rates.accepted(GREEN).isEmpty());
        assertTrue(rates.delivered(GREEN).isEmpty());
        clock.advance(Duration.ofSeconds(1));
        rates.sample(GREEN, 15, 7);
        assertEquals(10.0, rates.accepted(GREEN).getAsDouble());
        assertEquals(2.0, rates.delivered(GREEN).getAsDouble());
    }

    @Test
    void theRatesCoverTheOldestAndTheNewestSampleOfTheInterval() {
        for (int second = 0; second <= 90; second++) {
            rates.sample(GREEN, second * 10L, second * 2L);
            clock.advance(Duration.ofSeconds(1));
        }
        assertEquals(10.0, rates.accepted(GREEN).getAsDouble(), 1e-9);
        assertEquals(2.0, rates.delivered(GREEN).getAsDouble(), 1e-9);

        clock.advance(Duration.ofSeconds(59));
        rates.sample(GREEN, 90 * 10L, 90 * 2L);
        assertEquals(0.0, rates.accepted(GREEN).getAsDouble(), 1e-9, "the interval now holds only samples without change");
    }

    @Test
    void aPurgeClearsTheTargetsSamplesOnly() {
        rates.sample(GREEN, 0, 0);
        rates.sample(ClusterName.BLUE, 0, 0);
        clock.advance(Duration.ofSeconds(1));
        rates.sample(GREEN, 1, 1);
        rates.sample(ClusterName.BLUE, 1, 1);
        rates.clear(GREEN);
        assertTrue(rates.accepted(GREEN).isEmpty());
        assertEquals(1.0, rates.accepted(ClusterName.BLUE).getAsDouble());
    }
}
