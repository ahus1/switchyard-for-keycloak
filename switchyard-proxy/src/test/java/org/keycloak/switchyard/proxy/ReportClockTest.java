// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

class ReportClockTest {

    @Test
    void timestampsCatchUpAfterTimeSpentRunningOtherTests() {
        var now = new AtomicLong(100_000);
        var reports = new ReportClock(now::get);
        assertEquals(100_000, reports.next());
        now.addAndGet(30_000);
        assertEquals(130_000, reports.next());
    }

    @Test
    void reportsRemainOrderedWithinOneMillisecondAndAfterAClockAdjustment() {
        var now = new AtomicLong(100_000);
        var reports = new ReportClock(now::get);
        assertEquals(100_000, reports.next());
        assertEquals(100_001, reports.next());
        now.addAndGet(-1_000);
        assertEquals(100_002, reports.next());
    }
}
