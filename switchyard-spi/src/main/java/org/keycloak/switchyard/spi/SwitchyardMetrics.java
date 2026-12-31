// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import java.time.Duration;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.TimeGauge;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import org.keycloak.common.util.Time;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.CrossingChange;
import org.keycloak.switchyard.common.MissingReference;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.common.SwitchyardPayload;

/**
 * The extension's meters, created once for the fixed sets of their tags, so the hooks look up nothing by name;
 * without a registry, as while Keycloak's metrics are off, a no-op whose methods return at once (R-MET-19, D-215).
 */
public class SwitchyardMetrics {

    /** The no-op instance for a node with its metrics off. */
    public static final SwitchyardMetrics NONE = new SwitchyardMetrics();

    static final String APPLY_BATCHES = "switchyard.apply.batches";
    static final String SKIPPED_EVENTS = "switchyard.apply.skipped.events";
    static final String BUILD_INFO = "switchyard.build.info";
    static final String CAPTURE_ITEMS = "switchyard.capture.items";
    static final String BATCH_BYTES = "switchyard.capture.batch.bytes";
    static final String SEND = "switchyard.capture.send";
    static final String SEND_FAILURES = "switchyard.capture.send.failures";
    static final String LOCK_WAIT = "switchyard.guard.lock.wait";
    static final String OUTBOX_ENTRIES = "switchyard.outbox.entries";
    static final String OUTBOX_OLDEST_AGE = "switchyard.outbox.oldest.age";
    static final String OUTBOX_OLDEST_PENDING_AGE = "switchyard.outbox.oldest.pending.age";
    static final String OUTBOX_WRITTEN = "switchyard.outbox.written";
    static final String OUTBOX_CONFIRMED = "switchyard.outbox.confirmed";
    static final String OUTBOX_DEAD_LETTERED = "switchyard.outbox.dead.lettered";
    static final String OUTBOX_REMOVED = "switchyard.outbox.removed";
    static final String OUTBOX_MISSING_REFERENCE_RETRIES = "switchyard.outbox.missing.reference.retries";
    static final String PARKED_GROUPS = "switchyard.parked.groups";
    static final String RECEIPTS = "switchyard.receipts";
    static final String LISTED_ATTEMPTS = "switchyard.listed.attempts";
    static final String CROSSING_REFUSED = "switchyard.crossing.refused";
    static final String MISSING_REFERENCES = "switchyard.apply.missing.references";
    static final String SETTLED = "switchyard.settled";
    static final String RELEASED = "switchyard.released";

    /** The wire type of each item class, as the batch names it. */
    static final Map<Class<?>, String> TYPES = Arrays.stream(SwitchyardPayload.class.getAnnotation(JsonSubTypes.class).value())
            .collect(Collectors.toUnmodifiableMap(JsonSubTypes.Type::value, JsonSubTypes.Type::name));

    /** The outcome of a send that did not succeed (R-MET-6). */
    public enum Failure {
        TIMEOUT, FAILED, REJECTED;

        String tag() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** Why an obligation of this cluster ended before the other cluster applied it (R-MET-36). */
    public enum Settled {
        /** An applied change of the other cluster replaced it. */
        APPLY,
        /** A later change of this cluster replaced it. */
        LOCAL;

        String tag() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private SwitchyardMetrics() {
    }

    /**
     * The meters in the registry, or {@link #NONE} if it is a composite without registries, as Micrometer's global
     * registry is while Keycloak's metrics are off; Keycloak adds its registry before the factories' {@code postInit}.
     */
    public static SwitchyardMetrics of(MeterRegistry registry) {
        if (registry instanceof CompositeMeterRegistry composite && composite.getRegistries().isEmpty()) {
            return NONE;
        }
        return new Active(registry);
    }

    /** Counts the answer to a batch: {@code 200} as {@code applied}, every other status as {@code rejected} (R-MET-8). */
    public void applied(int status) {
    }

    /** Counts a stored event of an unknown type, {@code user} or {@code admin} (R-APL-21). */
    public void skippedEvent(String kind) {
    }

    /** Whether the meters count; the hooks skip the work for a count while they do not (R-MET-19). */
    public boolean enabled() {
        return false;
    }

    /** Counts the items of a batch per wire type in the capture state (R-MET-3). */
    public void items(List<SwitchyardPayload> items, CaptureState state) {
    }

    /** Counts {@code count} items of the wire type in the capture state (R-MET-3). */
    public void items(String type, CaptureState state, int count) {
    }

    /** The JSON size of a batch sent (R-MET-4). */
    public void batchBytes(int bytes) {
    }

    /** The duration of a captured batch's send, whatever its route or outcome (R-MET-5). */
    public void send(long nanos) {
    }

    /** A send that did not succeed (R-MET-6). */
    public void sendFailed(Failure failure) {
    }

    /** The wait for the race guard's lock, until taken or given up (R-MET-7). */
    public void lockWait(long nanos) {
    }

    /** The counts of the cluster's outbox as the node read them last, up to one more than the backlog limit; the gauges show {@code 0} before the first count (R-MET-27, R-MET-29). */
    public void outboxSummary(OutboxSummary summary) {
    }

    /** Entries written to the outbox (R-MET-27). */
    public void outboxWritten(int count) {
    }

    /** Entries that the other cluster confirmed as applied, once their transaction committed (R-MET-27, R-STA-45). */
    public void outboxConfirmed(long count) {
    }

    /** Entries that became dead letters (R-MET-27). */
    public void outboxDeadLettered(long count) {
    }

    /** Entries that an administrator removed (R-MET-27). */
    public void outboxRemoved(int count) {
    }

    /** A batch of the other cluster that the apply refused because its items of {@code type} would cross a change of this cluster, by the refusal's reason (R-MET-36). */
    public void crossingRefused(CrossingChange.Reason reason, String type) {
    }

    /** A batch of the other cluster that the apply refused because an item names an object of this kind that this cluster lacks (R-MET-37). */
    public void missingReference(MissingReference.Kind kind) {
    }

    /** A group of this cluster that the other cluster refused as it lacks an object of this kind, retried later (R-MET-37, R-SPI-127). */
    public void missingReferenceRetried(MissingReference.Kind kind) {
    }

    /** Obligations of this cluster that ended before the other cluster applied them, once their transaction committed (R-MET-36). */
    public void settled(Settled cause, int count) {
    }

    /** Obligations whose release the other cluster acknowledged (R-MET-36). */
    public void released(int count) {
    }

    private static final class Active extends SwitchyardMetrics {

        private final Counter applied;
        private final Counter rejected;
        private final Map<String, Counter> skipped;
        private final Map<String, Map<CaptureState, Counter>> items = new HashMap<>();
        private final DistributionSummary batchBytes;
        private final Timer send;
        private final Map<Failure, Counter> failures = new EnumMap<>(Failure.class);
        private final Timer lockWait;
        private final AtomicReference<OutboxSummary> outbox = new AtomicReference<>(OutboxSummary.EMPTY);
        private final Counter outboxWritten;
        private final Counter outboxConfirmed;
        private final Counter outboxDeadLettered;
        private final Counter outboxRemoved;
        private final MeterRegistry registry;
        private final Map<Settled, Counter> settled = new EnumMap<>(Settled.class);
        private final Map<MissingReference.Kind, Counter> missingReferences = new EnumMap<>(MissingReference.Kind.class);
        private final Map<MissingReference.Kind, Counter> missingReferenceRetries = new EnumMap<>(MissingReference.Kind.class);
        private final Counter released;

        Active(MeterRegistry registry) {
            this.registry = registry;
            Gauge.builder(BUILD_INFO, () -> 1).tag("version", Switchyard.VERSION)
                    .description("The version of the Switchyard extension").register(registry);
            applied = applyBatches(registry, "applied");
            rejected = applyBatches(registry, "rejected");
            skipped = Map.of("user", skippedEvents(registry, "user"), "admin", skippedEvents(registry, "admin"));
            for (String type : TYPES.values()) {
                Map<CaptureState, Counter> perState = new EnumMap<>(CaptureState.class);
                for (CaptureState state : CaptureState.values()) {
                    perState.put(state, Counter.builder(CAPTURE_ITEMS).tag("type", type).tag("state", state.name())
                            .description("Items this node sends while recording, or would send while asleep").register(registry));
                }
                items.put(type, perState);
            }
            batchBytes = DistributionSummary.builder(BATCH_BYTES).baseUnit("bytes")
                    .description("The JSON size of the batches this node sends").register(registry);
            send = Timer.builder(SEND)
                    .serviceLevelObjectives(Duration.ofMillis(25), Duration.ofMillis(50), Duration.ofMillis(100), Duration.ofMillis(200),
                            Duration.ofMillis(300), Duration.ofSeconds(1))
                    .description("The time of a captured batch's send on either route").register(registry);
            for (Failure failure : Failure.values()) {
                failures.put(failure, Counter.builder(SEND_FAILURES).tag("outcome", failure.tag())
                        .description("Sends of captured batches on either route that did not succeed").register(registry));
            }
            lockWait = Timer.builder(LOCK_WAIT).description("The wait for the race guard's lock").register(registry);
            outboxWritten = outboxCounter(registry, OUTBOX_WRITTEN, "Entries this node wrote to its cluster's outbox");
            outboxConfirmed = outboxCounter(registry, OUTBOX_CONFIRMED, "Outbox entries this node retired as applied by the other cluster");
            outboxDeadLettered = outboxCounter(registry, OUTBOX_DEAD_LETTERED, "Outbox entries this node made dead letters");
            outboxRemoved = outboxCounter(registry, OUTBOX_REMOVED, "Outbox entries an administrator removed on this node");
            // R-MET-27: every node reads the same table, so the tag scope=cluster tells dashboards not to sum the nodes' values
            Gauge.builder(OUTBOX_ENTRIES, outbox, current -> current.get().pending()).tag("status", "pending").tag("scope", "cluster")
                    .description("Entries of the cluster's outbox, by status, counted up to one more than the backlog limit").register(registry);
            Gauge.builder(OUTBOX_ENTRIES, outbox, current -> current.get().deadLetters()).tag("status", "dead_letter").tag("scope", "cluster")
                    .description("Entries of the cluster's outbox, by status, counted up to one more than the backlog limit").register(registry);
            TimeGauge.builder(OUTBOX_OLDEST_AGE, outbox, TimeUnit.MILLISECONDS, current -> {
                Long oldest = current.get().oldestCreatedAt();
                return oldest == null ? 0 : Math.max(0, Time.currentTimeMillis() - oldest);
            }).tag("scope", "cluster").description("The age of the oldest entry of the cluster's outbox, 0 without one").register(registry);
            TimeGauge.builder(OUTBOX_OLDEST_PENDING_AGE, outbox, TimeUnit.MILLISECONDS, current -> {
                Long oldest = current.get().oldestPendingCreatedAt();
                return oldest == null ? 0 : Math.max(0, Time.currentTimeMillis() - oldest);
            }).tag("scope", "cluster").description("The age of the oldest pending entry of the cluster's outbox, 0 without one").register(registry);
            // R-MET-36: as the outbox's gauges, counted by every node over the same tables
            Gauge.builder(PARKED_GROUPS, outbox, current -> current.get().crossings().parkedGroups()).tag("scope", "cluster")
                    .description("The cluster's groups that the other cluster refused, parked until its change settles them").register(registry);
            Gauge.builder(RECEIPTS, outbox, current -> current.get().crossings().receipts()).tag("scope", "cluster")
                    .description("Receipts of the other cluster's applied obligations that it has not released yet").register(registry);
            Gauge.builder(LISTED_ATTEMPTS, outbox, current -> current.get().crossings().listedAttempts()).tag("scope", "cluster")
                    .description("The other cluster's attempts that a confirmation listed, refused until released").register(registry);
            for (Settled cause : Settled.values()) {
                settled.put(cause, Counter.builder(SETTLED).tag("cause", cause.tag())
                        .description("Obligations of this cluster that a later change replaced before the other cluster applied them").register(registry));
            }
            released = Counter.builder(RELEASED).description("Obligations whose release the other cluster acknowledged").register(registry);
            for (CrossingChange.Reason reason : CrossingChange.Reason.values()) {
                TYPES.values().forEach(type -> crossingCounter(reason, type));
            }
            for (MissingReference.Kind kind : MissingReference.Kind.values()) {
                missingReferences.put(kind, Counter.builder(MISSING_REFERENCES).tag("kind", kind.code())
                        .description("Batches of the other cluster that the apply refused, as an item names an object of this kind that this cluster lacks").register(registry));
                missingReferenceRetries.put(kind, Counter.builder(OUTBOX_MISSING_REFERENCE_RETRIES).tag("kind", kind.code())
                        .description("Groups of this cluster's outbox retried, as the other cluster lacks an object of this kind that they name").register(registry));
            }
        }

        private Counter crossingCounter(CrossingChange.Reason reason, String type) {
            // registering again returns the counter registered from the start
            return Counter.builder(CROSSING_REFUSED).tag("reason", reason.name().toLowerCase(Locale.ROOT)).tag("type", Objects.requireNonNullElse(type, "unknown"))
                    .description("Batches of the other cluster that the apply refused, as their items of this type would cross a change of this cluster").register(registry);
        }

        private static Counter outboxCounter(MeterRegistry registry, String name, String description) {
            return Counter.builder(name).description(description).register(registry);
        }

        private static Counter applyBatches(MeterRegistry registry, String outcome) {
            return Counter.builder(APPLY_BATCHES).tag("outcome", outcome)
                    .description("Batches the proxy delivered to this node, by outcome").register(registry);
        }

        private static Counter skippedEvents(MeterRegistry registry, String kind) {
            return Counter.builder(SKIPPED_EVENTS).tag("kind", kind)
                    .description("Stored events of a type this Keycloak does not know, which the apply skipped").register(registry);
        }

        @Override
        public void applied(int status) {
            (status == 200 ? applied : rejected).increment();
        }

        @Override
        public void skippedEvent(String kind) {
            skipped.get(kind).increment();
        }

        @Override
        public boolean enabled() {
            return true;
        }

        @Override
        public void items(List<SwitchyardPayload> batch, CaptureState state) {
            batch.stream().collect(Collectors.groupingBy(item -> TYPES.get(item.getClass()), Collectors.counting()))
                    .forEach((type, count) -> items(type, state, count.intValue()));
        }

        @Override
        public void items(String type, CaptureState state, int count) {
            items.get(type).get(state).increment(count);
        }

        @Override
        public void batchBytes(int bytes) {
            batchBytes.record(bytes);
        }

        @Override
        public void send(long nanos) {
            send.record(Duration.ofNanos(nanos));
        }

        @Override
        public void sendFailed(Failure failure) {
            failures.get(failure).increment();
        }

        @Override
        public void lockWait(long nanos) {
            lockWait.record(Duration.ofNanos(nanos));
        }

        @Override
        public void outboxSummary(OutboxSummary summary) {
            outbox.set(summary);
        }

        @Override
        public void outboxWritten(int count) {
            outboxWritten.increment(count);
        }

        @Override
        public void outboxConfirmed(long count) {
            outboxConfirmed.increment(count);
        }

        @Override
        public void outboxDeadLettered(long count) {
            outboxDeadLettered.increment(count);
        }

        @Override
        public void outboxRemoved(int count) {
            outboxRemoved.increment(count);
        }

        @Override
        public void crossingRefused(CrossingChange.Reason reason, String type) {
            crossingCounter(reason, type).increment();
        }

        @Override
        public void missingReference(MissingReference.Kind kind) {
            missingReferences.get(kind).increment();
        }

        @Override
        public void missingReferenceRetried(MissingReference.Kind kind) {
            missingReferenceRetries.get(kind).increment();
        }

        @Override
        public void settled(Settled cause, int count) {
            settled.get(cause).increment(count);
        }

        @Override
        public void released(int count) {
            released.increment(count);
        }
    }
}
