// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.keycloak.common.util.Time;
import org.keycloak.switchyard.common.CrossingChange;
import org.keycloak.switchyard.common.MissingReference;
import org.keycloak.switchyard.common.OutboxSummary;

class SwitchyardMetricsTest {

    /** R-MET-19: Micrometer's global registry has no registries while Keycloak's metrics are off. */
    @Test
    void noOpWithoutARegistry() {
        CompositeMeterRegistry global = new CompositeMeterRegistry();
        SwitchyardMetrics metrics = SwitchyardMetrics.of(global);

        assertSame(SwitchyardMetrics.NONE, metrics);
        metrics.applied(200);
        metrics.skippedEvent("user");
        assertEquals(0, global.getMeters().size());
    }

    /** R-MET-19: every meter with its fixed tags is there before the first count. */
    @Test
    void metersFromTheStart() {
        MeterRegistry registry = new SimpleMeterRegistry();
        CompositeMeterRegistry global = new CompositeMeterRegistry();
        global.add(registry);

        assertNotSame(SwitchyardMetrics.NONE, SwitchyardMetrics.of(global));
        assertEquals(1, registry.get(SwitchyardMetrics.BUILD_INFO).tag("version", Switchyard.VERSION).gauge().value());
        for (String outcome : new String[] {"applied", "rejected"}) {
            assertEquals(0, registry.get(SwitchyardMetrics.APPLY_BATCHES).tag("outcome", outcome).counter().count());
        }
        for (String kind : new String[] {"user", "admin"}) {
            assertEquals(0, registry.get(SwitchyardMetrics.SKIPPED_EVENTS).tag("kind", kind).counter().count());
        }
        assertEquals(13 * 2, registry.find(SwitchyardMetrics.CAPTURE_ITEMS).counters().size(), "every item type in both capture states");
        assertEquals(0, registry.get(SwitchyardMetrics.CAPTURE_ITEMS).tag("type", "USER_SESSIONS").tag("state", "SLEEPING").counter().count());
        for (SwitchyardMetrics.Failure failure : SwitchyardMetrics.Failure.values()) {
            assertEquals(0, registry.get(SwitchyardMetrics.SEND_FAILURES).tag("outcome", failure.tag()).counter().count());
        }
        assertEquals(0, registry.get(SwitchyardMetrics.BATCH_BYTES).summary().count());
        assertEquals(0, registry.get(SwitchyardMetrics.SEND).timer().count());
        // R-MET-5: the six fixed buckets
        assertEquals(List.of(0.025, 0.05, 0.1, 0.2, 0.3, 1.0), Arrays.stream(registry.get(SwitchyardMetrics.SEND).timer().takeSnapshot().histogramCounts())
                .map(bucket -> bucket.bucket(TimeUnit.SECONDS)).toList());
        assertEquals(0, registry.get(SwitchyardMetrics.LOCK_WAIT).timer().count());
    }

    /** R-MET-8: a 200 counts as applied, every other answer as rejected. */
    @Test
    void countsTheApplyOutcomes() {
        MeterRegistry registry = new SimpleMeterRegistry();
        SwitchyardMetrics metrics = SwitchyardMetrics.of(registry);

        metrics.applied(200);
        metrics.applied(422);
        metrics.applied(400);
        metrics.skippedEvent("admin");

        assertEquals(1, registry.get(SwitchyardMetrics.APPLY_BATCHES).tag("outcome", "applied").counter().count());
        assertEquals(2, registry.get(SwitchyardMetrics.APPLY_BATCHES).tag("outcome", "rejected").counter().count());
        assertEquals(1, registry.get(SwitchyardMetrics.SKIPPED_EVENTS).tag("kind", "admin").counter().count());
    }

    /** R-MET-27: every meter from the start, the gauges at 0 until the relay reads the counts, tagged as the cluster's. */
    @Test
    void outboxMeters() {
        MeterRegistry registry = new SimpleMeterRegistry();
        SwitchyardMetrics metrics = SwitchyardMetrics.of(registry);
        for (String name : List.of(SwitchyardMetrics.OUTBOX_WRITTEN, SwitchyardMetrics.OUTBOX_CONFIRMED, SwitchyardMetrics.OUTBOX_DEAD_LETTERED,
                SwitchyardMetrics.OUTBOX_REMOVED)) {
            assertEquals(0, registry.get(name).counter().count(), name);
        }
        assertEquals(0, registry.get(SwitchyardMetrics.OUTBOX_ENTRIES).tag("status", "pending").tag("scope", "cluster").gauge().value());
        assertEquals(0, registry.get(SwitchyardMetrics.OUTBOX_OLDEST_AGE).tag("scope", "cluster").timeGauge().value(TimeUnit.SECONDS));
        assertEquals(0, registry.get(SwitchyardMetrics.OUTBOX_OLDEST_PENDING_AGE).tag("scope", "cluster").timeGauge().value(TimeUnit.SECONDS));

        metrics.outboxSummary(new OutboxSummary(3, 1, Time.currentTimeMillis() - 60_000, Time.currentTimeMillis() - 30_000, null, OutboxSummary.Crossings.NONE));
        assertEquals(3, registry.get(SwitchyardMetrics.OUTBOX_ENTRIES).tag("status", "pending").tag("scope", "cluster").gauge().value());
        assertEquals(1, registry.get(SwitchyardMetrics.OUTBOX_ENTRIES).tag("status", "dead_letter").tag("scope", "cluster").gauge().value());
        double age = registry.get(SwitchyardMetrics.OUTBOX_OLDEST_AGE).timeGauge().value(TimeUnit.SECONDS);
        assertEquals(60, age, 5);
        assertEquals(30, registry.get(SwitchyardMetrics.OUTBOX_OLDEST_PENDING_AGE).timeGauge().value(TimeUnit.SECONDS), 5);
        metrics.outboxSummary(new OutboxSummary(0, 1, Time.currentTimeMillis() - 60_000, null, null, OutboxSummary.Crossings.NONE));
        assertEquals(0, registry.get(SwitchyardMetrics.OUTBOX_OLDEST_PENDING_AGE).timeGauge().value(TimeUnit.SECONDS));
        metrics.outboxSummary(OutboxSummary.EMPTY);
        assertEquals(0, registry.get(SwitchyardMetrics.OUTBOX_OLDEST_AGE).timeGauge().value(TimeUnit.SECONDS));
        assertEquals(0, registry.get(SwitchyardMetrics.OUTBOX_OLDEST_PENDING_AGE).timeGauge().value(TimeUnit.SECONDS));

        metrics.outboxWritten(4);
        metrics.outboxConfirmed(3);
        metrics.outboxDeadLettered(1);
        metrics.outboxRemoved(2);
        assertEquals(4, registry.get(SwitchyardMetrics.OUTBOX_WRITTEN).counter().count());
        assertEquals(3, registry.get(SwitchyardMetrics.OUTBOX_CONFIRMED).counter().count());
        assertEquals(1, registry.get(SwitchyardMetrics.OUTBOX_DEAD_LETTERED).counter().count());
        assertEquals(2, registry.get(SwitchyardMetrics.OUTBOX_REMOVED).counter().count());
    }

    /** R-MET-36: the crossing gauges read the last summary, the counters count refusals by reason and type, settling by cause and releases. */
    @Test
    void crossingMeters() {
        MeterRegistry registry = new SimpleMeterRegistry();
        SwitchyardMetrics metrics = SwitchyardMetrics.of(registry);
        for (String name : List.of(SwitchyardMetrics.PARKED_GROUPS, SwitchyardMetrics.RECEIPTS, SwitchyardMetrics.LISTED_ATTEMPTS)) {
            assertEquals(0, registry.get(name).tag("scope", "cluster").gauge().value(), name);
        }
        assertEquals(0, registry.get(SwitchyardMetrics.SETTLED).tag("cause", "apply").counter().count());
        assertEquals(0, registry.get(SwitchyardMetrics.SETTLED).tag("cause", "local").counter().count());
        assertEquals(0, registry.get(SwitchyardMetrics.RELEASED).counter().count());
        assertEquals(13 * 3, registry.find(SwitchyardMetrics.CROSSING_REFUSED).counters().size(), "every item type for each reason");

        metrics.outboxSummary(new OutboxSummary(0, 0, null, null, null, new OutboxSummary.Crossings(2, Time.currentTimeMillis(), 5, 7)));
        assertEquals(2, registry.get(SwitchyardMetrics.PARKED_GROUPS).gauge().value());
        assertEquals(5, registry.get(SwitchyardMetrics.RECEIPTS).gauge().value());
        assertEquals(7, registry.get(SwitchyardMetrics.LISTED_ATTEMPTS).gauge().value());

        metrics.crossingRefused(CrossingChange.Reason.SERVING, "USER");
        metrics.crossingRefused(CrossingChange.Reason.SERVING, "USER");
        metrics.crossingRefused(CrossingChange.Reason.LISTED, "USER_SESSIONS");
        metrics.settled(SwitchyardMetrics.Settled.APPLY, 3);
        metrics.settled(SwitchyardMetrics.Settled.LOCAL, 1);
        metrics.released(4);
        assertEquals(2, registry.get(SwitchyardMetrics.CROSSING_REFUSED).tag("reason", "serving").tag("type", "USER").counter().count());
        assertEquals(1, registry.get(SwitchyardMetrics.CROSSING_REFUSED).tag("reason", "listed").tag("type", "USER_SESSIONS").counter().count());
        assertEquals(3, registry.get(SwitchyardMetrics.SETTLED).tag("cause", "apply").counter().count());
        assertEquals(1, registry.get(SwitchyardMetrics.SETTLED).tag("cause", "local").counter().count());
        assertEquals(4, registry.get(SwitchyardMetrics.RELEASED).counter().count());
    }

    /** R-MET-37: the refusals for a missing object count by its kind, each kind from zero. */
    @Test
    void missingReferencesByKind() {
        MeterRegistry registry = new SimpleMeterRegistry();
        SwitchyardMetrics metrics = SwitchyardMetrics.of(registry);
        assertEquals(MissingReference.Kind.values().length, registry.find(SwitchyardMetrics.MISSING_REFERENCES).counters().size());

        metrics.missingReference(MissingReference.Kind.REALM_ROLE);
        metrics.missingReference(MissingReference.Kind.REALM_ROLE);
        metrics.missingReference(MissingReference.Kind.USER);
        assertEquals(2, registry.get(SwitchyardMetrics.MISSING_REFERENCES).tag("kind", "realm_role").counter().count());
        assertEquals(1, registry.get(SwitchyardMetrics.MISSING_REFERENCES).tag("kind", "user").counter().count());
        assertEquals(0, registry.get(SwitchyardMetrics.MISSING_REFERENCES).tag("kind", "client_scope").counter().count());

        metrics.missingReferenceRetried(MissingReference.Kind.CLIENT);
        assertEquals(1, registry.get(SwitchyardMetrics.OUTBOX_MISSING_REFERENCE_RETRIES).tag("kind", "client").counter().count());
        assertEquals(0, registry.get(SwitchyardMetrics.OUTBOX_MISSING_REFERENCE_RETRIES).tag("kind", "user").counter().count());
    }
}
