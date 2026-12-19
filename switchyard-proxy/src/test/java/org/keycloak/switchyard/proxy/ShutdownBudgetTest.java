// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;

import org.junit.jupiter.api.Test;

// R-PRX-147, R-PRX-50, D-354: one monotonic deadline shared by Quarkus's request wait and the departure, on a fake clock
class ShutdownBudgetTest {

    private long now = 5_000;
    private final ShutdownBudget budget = new ShutdownBudget(() -> now);

    private void advance(Duration duration) {
        now += duration.toNanos();
    }

    @Test
    void theDepartureDeadlineIsFixedOnceAndCappedAndLaterTimeIsNotGivenBack() {
        budget.observe(Duration.ofSeconds(5), Duration.ofSeconds(60));
        advance(Duration.ofSeconds(5));
        var remaining = budget.departure();
        assertEquals(Duration.ofSeconds(20), remaining.get());
        advance(Duration.ofSeconds(7));
        assertEquals(Duration.ofSeconds(13), remaining.get());
        advance(Duration.ofSeconds(30));
        assertEquals(Duration.ZERO, remaining.get());
    }

    @Test
    void withoutADeadlineTheDepartureHasNoTime() {
        assertEquals(Duration.ZERO, budget.departure().get());
    }

    @Test
    void withoutAnObservationThereIsNoTime() {
        assertEquals(Duration.ZERO, budget.departureTime());
    }

    @Test
    void theDefaultsLeaveTheWholeTimeoutWhenNothingWasInFlight() {
        budget.observe(Duration.ofSeconds(5), Duration.ofSeconds(20));
        advance(Duration.ofSeconds(5));
        assertEquals(Duration.ofSeconds(20), budget.departureTime());
    }

    @Test
    void theRequestWaitConsumesTheDepartureTime() {
        budget.observe(Duration.ofSeconds(5), Duration.ofSeconds(20));
        advance(Duration.ofSeconds(5 + 12));
        assertEquals(Duration.ofSeconds(8), budget.departureTime());
        advance(Duration.ofSeconds(8));
        assertEquals(Duration.ZERO, budget.departureTime());
        advance(Duration.ofSeconds(30));
        assertEquals(Duration.ZERO, budget.departureTime());
    }

    @Test
    void aLongerTimeoutIsCappedAtTwentySecondsAndShrinksOnlyBelowTheCap() {
        budget.observe(Duration.ofSeconds(1), Duration.ofSeconds(60));
        advance(Duration.ofSeconds(1));
        assertEquals(Duration.ofSeconds(20), budget.departureTime());
        advance(Duration.ofSeconds(39));
        assertEquals(Duration.ofSeconds(20), budget.departureTime());
        advance(Duration.ofSeconds(11));
        assertEquals(Duration.ofSeconds(10), budget.departureTime());
    }

    @Test
    void timeBeforeTheShutdownEventInOtherCallbacksIsNotGivenBack() {
        budget.observe(Duration.ZERO, Duration.ofSeconds(20));
        advance(Duration.ofSeconds(3));
        assertEquals(Duration.ofSeconds(17), budget.departureTime());
    }

    @Test
    void aMissingZeroOrNegativeTimeoutOrANegativeDelayIsHandledWithoutADeadlineWhereQuarkusSetsNoBound() {
        budget.observe(Duration.ofSeconds(5), null);
        assertEquals(Duration.ZERO, budget.departureTime());
        budget.observe(Duration.ofSeconds(5), Duration.ZERO);
        assertEquals(Duration.ZERO, budget.departureTime());
        budget.observe(Duration.ofSeconds(5), Duration.ofSeconds(-3));
        assertEquals(Duration.ZERO, budget.departureTime());
    }

    @Test
    void aNegativeDelayCountsAsNone() {
        budget.observe(Duration.ofSeconds(-9), Duration.ofSeconds(4));
        assertEquals(Duration.ofSeconds(4), budget.departureTime());
    }

    @Test
    void arithmeticSaturatesInsteadOfOverflowing() {
        budget.observe(Duration.ofSeconds(Long.MAX_VALUE / 2), Duration.ofSeconds(Long.MAX_VALUE / 2));
        advance(Duration.ofDays(365));
        assertEquals(Duration.ofSeconds(20), budget.departureTime());
    }

    @Test
    void theClockMayWrapAround() {
        now = Long.MAX_VALUE - 1_000;
        budget.observe(Duration.ofNanos(500), Duration.ofSeconds(10));
        now += 5_000_000_000L;
        assertEquals(Duration.ofNanos(10_000_000_000L + 500 - 5_000_000_000L), budget.departureTime());
    }

    @Test
    void theFirstObservationCounts() {
        budget.observe(Duration.ZERO, Duration.ofSeconds(10));
        advance(Duration.ofSeconds(4));
        budget.observe(Duration.ZERO, Duration.ofSeconds(100));
        assertEquals(Duration.ofSeconds(6), budget.departureTime());
    }
}
