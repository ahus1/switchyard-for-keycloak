// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.Mode;

/** Holds the proxy's mode, desired capture state and last change, and changes them only by compare-and-set (C-10, C-12, D-77). */
public interface StateStore {

    /**
     * The state of the proxy.
     *
     * @param capture   the desired capture state, or {@code null} while it is unknown (R-PRX-29)
     * @param changedAt when the state last changed, or {@code null} if it never did since the initial state
     * @param changedBy the source of the last change, for example {@code cutover}, or {@code null}
     * @param captureChangedAt when the capture state last changed, or {@code null} while it is unknown (R-CAP-18)
     * @param drainDeadline when the drain in progress ends, or {@code null} while not draining; a drain without one never ends by itself (R-PRX-42)
     * @param timeline the latest changes (R-STA-16)
     * @param captureRoundDone whether each cluster has answered or failed its first capture report since the proxy started, and the adoption that
     *                         followed has run; never written to the state file, so each start waits for a new round (R-PRX-100, D-294)
     * @param route    the route of replication that the operator chose, {@code proxy} until they choose another (R-PRX-110)
     * @param controller the desired-state version, membership, counters and barrier intent, {@link ControllerState#EMPTY} while unused (D-312)
     */
    record State(Mode mode, CaptureState capture, Instant changedAt, String changedBy, Instant captureChangedAt, Instant drainDeadline,
            Timeline timeline, boolean captureRoundDone, CaptureRoute route, ControllerState controller) {

        public State {
            route = route == null ? CaptureRoute.PROXY : route;
            controller = controller == null ? ControllerState.EMPTY : controller;
        }

        public State(Mode mode, CaptureState capture, Instant changedAt, String changedBy, Instant captureChangedAt, Instant drainDeadline,
                Timeline timeline, boolean captureRoundDone, CaptureRoute route) {
            this(mode, capture, changedAt, changedBy, captureChangedAt, drainDeadline, timeline, captureRoundDone, route, ControllerState.EMPTY);
        }

        public State(Mode mode, CaptureState capture, Instant changedAt, String changedBy) {
            this(mode, capture, changedAt, changedBy, null, null, Timeline.empty());
        }

        public State(Mode mode, CaptureState capture, Instant changedAt, String changedBy, Instant captureChangedAt, Instant drainDeadline,
                Timeline timeline) {
            this(mode, capture, changedAt, changedBy, captureChangedAt, drainDeadline, timeline, false, CaptureRoute.PROXY);
        }

        /** Whether the proxy knows whether to freeze: from the state file, or from the first round of capture reports (R-PRX-100). */
        public boolean captureDecided() {
            return capture != null || captureRoundDone;
        }

        State withCaptureRoundDone() {
            return new State(mode, capture, changedAt, changedBy, captureChangedAt, drainDeadline, timeline, true, route, controller);
        }

        State withRoute(CaptureRoute next) {
            return new State(mode, capture, changedAt, changedBy, captureChangedAt, drainDeadline, timeline, captureRoundDone, next, controller);
        }

        State withController(ControllerState next) {
            return new State(mode, capture, changedAt, changedBy, captureChangedAt, drainDeadline, timeline, captureRoundDone, route, next);
        }

        /** Whether the drain's time has passed, so the closing step runs (R-PRX-44). */
        public boolean closing(Instant now) {
            return mode.draining() && drainDeadline != null && !now.isBefore(drainDeadline);
        }

        /** Whether the latest request of the drain in progress forced the cutover, so its waits for pending batches are skipped (R-PRX-46). */
        public boolean forced() {
            List<Timeline.Entry> entries = timeline.entries();
            for (int i = entries.size() - 1; i >= 0; i--) {
                Timeline.Entry entry = entries.get(i);
                if (entry.kind() == Timeline.Kind.MODE || entry.kind() == Timeline.Kind.DEADLINE) {
                    return mode.draining() && entry.forcedPending() != null;
                }
            }
            return false;
        }

        State withMode(Mode next, Instant now, String source, String by, Map<ClusterName, Timeline.Counters> counters, Instant deadline,
                Long forcedPending) {
            Long drainMillis = null;
            if (mode.draining()) {
                Instant started = changedAt;
                List<Timeline.Entry> entries = timeline.entries();
                for (int i = entries.size() - 1; i >= 0; i--) {
                    Timeline.Entry entry = entries.get(i);
                    if (entry.kind() == Timeline.Kind.MODE && mode.name().equals(entry.to())) {
                        started = entry.at();
                        break;
                    }
                }
                drainMillis = started == null ? null : Math.max(0, now.toEpochMilli() - started.toEpochMilli());
            }
            Instant nextDeadline = next.draining() ? deadline : null;
            var entry = new Timeline.Entry(now, Timeline.Kind.MODE, mode.name(), next.name(), by, drainMillis, counters, nextDeadline,
                    next.draining() ? forcedPending : null);
            return new State(next, capture, now, source, captureChangedAt, nextDeadline, timeline.with(entry), captureRoundDone, route, controller);
        }

        /**
         * The return from a drain to {@code next}: the mode changes, the desired-state version advances and the return barrier names that version, in one state,
         * so no proxy can acknowledge the version without the returned mode, and the mode cannot return without a barrier (D-317).
         */
        State withReturn(Mode next, Instant now, String source, String by, Map<ClusterName, Timeline.Counters> counters) {
            State returned = withMode(next, now, source, by, counters, null, null);
            long version = Math.addExact(controller.desiredVersion(), 1);
            return returned.withController(controller.published(version, new ControllerState.ReturnBarrier(version, now, by)));
        }

        State withDeadline(Instant now, Instant deadline, String source, String by, Long forcedPending) {
            var entry = new Timeline.Entry(now, Timeline.Kind.DEADLINE, null, mode.name(), by, null, null, deadline, forcedPending);
            return new State(mode, capture, now, source, captureChangedAt, deadline, timeline.with(entry), captureRoundDone, route, controller);
        }

        State withRefusal(Instant now, Mode requested, String by, long pendingBatches) {
            var entry = new Timeline.Entry(now, Timeline.Kind.REFUSED, mode.name(), requested.name(), by, null, null, null, null, pendingBatches);
            return new State(mode, capture, changedAt, changedBy, captureChangedAt, drainDeadline, timeline.with(entry), captureRoundDone, route, controller);
        }

        /** Whether the timeline already records the closing step of the drain in progress. */
        boolean closingRecorded() {
            List<Timeline.Entry> entries = timeline.entries();
            for (int i = entries.size() - 1; i >= 0; i--) {
                Timeline.Kind kind = entries.get(i).kind();
                if (kind == Timeline.Kind.CLOSING) {
                    return true;
                }
                if (kind == Timeline.Kind.MODE || kind == Timeline.Kind.DEADLINE) {
                    return false;
                }
            }
            return false;
        }

        State withClosing(Instant now, String by) {
            var entry = new Timeline.Entry(now, Timeline.Kind.CLOSING, null, mode.name(), by, null, null, null);
            return new State(mode, capture, changedAt, changedBy, captureChangedAt, drainDeadline, timeline.with(entry), captureRoundDone, route, controller);
        }

        /** The hash of the rules file that the latest entry holding one records, or {@code null} (R-STA-21). */
        String lastRulesHash() {
            List<Timeline.Entry> entries = timeline.entries();
            for (int i = entries.size() - 1; i >= 0; i--) {
                if (entries.get(i).rulesHash() != null) {
                    return entries.get(i).rulesHash();
                }
            }
            return null;
        }

        /** Whether the proxy records its starts and stops: while Switchyard records or a drain is open (R-STA-22). */
        boolean busy() {
            return capture == CaptureState.RECORDING || mode.draining();
        }

        State withRules(Instant now, String hash, String by) {
            var entry = new Timeline.Entry(now, Timeline.Kind.RULES, null, null, by, null, null, null, null, null, hash, null, null);
            return new State(mode, capture, changedAt, changedBy, captureChangedAt, drainDeadline, timeline.with(entry), captureRoundDone, route, controller);
        }

        State withStart(Instant now, String version, String hash, boolean lastStopGraceful) {
            if (!busy()) {
                return this;
            }
            var entry = new Timeline.Entry(now, Timeline.Kind.START, null, null, null, null, null, null, null, null, hash, version, lastStopGraceful);
            return new State(mode, capture, changedAt, changedBy, captureChangedAt, drainDeadline, timeline.with(entry), captureRoundDone, route, controller);
        }

        State withStop(Instant now, Map<ClusterName, Timeline.Counters> counters) {
            if (!busy()) {
                return this;
            }
            var entry = new Timeline.Entry(now, Timeline.Kind.STOP, null, null, null, null, counters);
            return new State(mode, capture, changedAt, changedBy, captureChangedAt, drainDeadline, timeline.with(entry), captureRoundDone, route, controller);
        }

        State withCapture(CaptureState next, Instant now, String source, String by, String rulesHash) {
            if (next == capture) {
                return new State(mode, next, now, source, captureChangedAt, drainDeadline, timeline, captureRoundDone, route, controller);
            }
            var entry = new Timeline.Entry(now, Timeline.Kind.CAPTURE, capture == null ? null : capture.name(), next.name(), by, null, null, null, null, null,
                    next == CaptureState.RECORDING ? rulesHash : null, null, null);
            return new State(mode, next, now, source, now, drainDeadline, timeline.with(entry), captureRoundDone, route, controller);
        }

        State cleared(Instant now, String by) {
            var entry = new Timeline.Entry(now, Timeline.Kind.CLEARED, null, null, by, null, null);
            List<Timeline.Entry> kept = new ArrayList<>(List.of(entry));
            if (mode.draining()) {
                List<Timeline.Entry> entries = timeline.entries();
                for (int i = entries.size() - 1; i >= 0; i--) {
                    Timeline.Entry previous = entries.get(i);
                    if (previous.kind() == Timeline.Kind.MODE || previous.kind() == Timeline.Kind.DEADLINE) {
                        kept.add(previous);
                        break;
                    }
                }
            }
            return new State(mode, capture, changedAt, changedBy, captureChangedAt, drainDeadline, new Timeline(kept, 0), captureRoundDone, route, controller);
        }
    }

    State current();

    /** Refuses a return that does not leave a drain for the steady mode it started from (R-PRX-140). */
    static void requireReturn(Mode expected, Mode next) {
        Mode origin = switch (expected) {
            case DRAINING_TO_GREEN -> Mode.BLUE;
            case DRAINING_TO_BLUE -> Mode.GREEN;
            default -> null;
        };
        if (origin != next) {
            throw new IllegalArgumentException("A return leaves a drain for the steady mode it started from: " + expected + " -> " + next);
        }
    }

    /**
     * Sets the mode to {@code next} only if it is still {@code expected}; returns whether it did.
     * The capture state stays as it is.
     *
     * @throws StateWriteException if the state could not be persisted; the previous state then remains (R-PRX-32)
     */
    default boolean compareAndSet(Mode expected, Mode next, String source) {
        return compareAndSet(expected, next, source, source, null, null);
    }

    /**
     * As above; {@code by} is who changed it for the timeline, and {@code counters} the queue counters of each cluster at the switch.
     * The state and its timeline entry are written together (R-STA-16).
     */
    default boolean compareAndSet(Mode expected, Mode next, String source, String by, Map<ClusterName, Timeline.Counters> counters) {
        return compareAndSet(expected, next, source, by, counters, null);
    }

    /**
     * As above; {@code drainDeadline} is when the drain ends if {@code next} is a draining mode, and ignored otherwise (R-PRX-42).
     */
    default boolean compareAndSet(Mode expected, Mode next, String source, String by, Map<ClusterName, Timeline.Counters> counters, Instant drainDeadline) {
        return compareAndSet(expected, next, source, by, counters, drainDeadline, null);
    }

    /**
     * As above; {@code forcedPending} is the number of batches pending toward the target when the request forced the cutover, and {@code null} for one that did not;
     * it is kept in the timeline entry and ignored unless {@code next} is a draining mode (R-PRX-46).
     */
    boolean compareAndSet(Mode expected, Mode next, String source, String by, Map<ClusterName, Timeline.Counters> counters, Instant drainDeadline,
            Long forcedPending);

    /**
     * Ends the drain in progress by returning to the steady mode {@code next}, only if the mode is still {@code expected}; returns whether it did.
     * The mode, the new desired-state version and the return barrier that names it are written together; a return ends the drain's protections at once (D-317).
     *
     * @throws IllegalArgumentException if {@code expected} is not draining or {@code next} is
     * @throws StateWriteException if the state could not be persisted; the previous state then remains (R-PRX-32)
     */
    boolean returnFromDrain(Mode expected, Mode next, String source, String by, Map<ClusterName, Timeline.Counters> counters);

    /**
     * Moves the deadline of the drain in progress to {@code deadline} only if the mode is still {@code expected}; returns whether it did.
     * The state and its timeline entry are written together (R-PRX-42).
     *
     * @throws StateWriteException if the state could not be persisted; the previous state then remains (R-PRX-32)
     */
    default boolean moveDrainDeadline(Mode expected, Instant deadline, String source, String by) {
        return moveDrainDeadline(expected, deadline, source, by, null);
    }

    /** As above; {@code forcedPending} is as for {@code compareAndSet}, and the request that moves the deadline decides whether the drain is forced from now on. */
    boolean moveDrainDeadline(Mode expected, Instant deadline, String source, String by, Long forcedPending);

    /**
     * Records in the timeline that the closing step of the drain began, once per drain, only if the mode is still {@code expected};
     * returns whether it wrote an entry (R-PRX-44).
     *
     * @throws StateWriteException if the state could not be persisted; the previous state then remains (R-PRX-32)
     */
    boolean recordClosing(Mode expected, String by);

    /**
     * Records in the timeline that the entry step refused a request for {@code requested}, leaving everything else as it is (R-DLV-13).
     *
     * @throws StateWriteException if the state could not be persisted; the previous state then remains (R-PRX-32)
     */
    void recordRefusal(Mode requested, String by, long pendingBatches);

    /**
     * Sets the desired capture state; the mode stays as it is.
     *
     * @throws StateWriteException if the state could not be persisted; the previous state then remains (R-PRX-32)
     */
    default void setCapture(CaptureState next, String source) {
        setCapture(next, source, source, null);
    }

    /** As above; {@code by} is who changed it for the timeline. */
    default void setCapture(CaptureState next, String source, String by) {
        setCapture(next, source, by, null);
    }

    /** As above; {@code rulesHash} is the hash of the rules file in effect, which the timeline entry of a change to {@code RECORDING} holds (R-STA-21). */
    void setCapture(CaptureState next, String source, String by, String rulesHash);

    /**
     * Sets the route of replication that the operator chose; the mode and the capture state stay as they are (R-PRX-110).
     *
     * @throws StateWriteException if the state could not be persisted; the previous state then remains (R-PRX-32)
     */
    void setRoute(CaptureRoute next);

    /**
     * Records in the timeline that the rules file with {@code hash} applies from now on, only if it differs from the last hash the timeline holds;
     * returns whether it wrote an entry (R-STA-21).
     *
     * @throws StateWriteException if the state could not be persisted; the previous state then remains (R-PRX-32)
     */
    boolean recordRules(String hash, String by);

    /**
     * Marks the proxy as running, and records its start in the timeline while Switchyard records or a drain is open (R-STA-22).
     * {@code rulesHash} is {@code null} without a rules file.
     *
     * @throws StateWriteException if the state could not be persisted
     */
    void recordStart(String version, String rulesHash);

    /**
     * Marks the proxy as stopped gracefully, and records the stop with the counters of each cluster's queue in the timeline while Switchyard records or a drain is open (R-STA-22).
     *
     * @throws StateWriteException if the state could not be persisted
     */
    void recordStop(Map<ClusterName, Timeline.Counters> counters);

    /** Whether the proxy before this one stopped gracefully; true when nothing is known, as on a first start or after an upgrade from a state file without the information (D-199). */
    default boolean lastStopGraceful() {
        return true;
    }

    /**
     * Sets the desired capture state only while it is unknown; returns whether it did (R-PRX-29).
     *
     * @throws StateWriteException if the state could not be persisted; the previous state then remains (R-PRX-32)
     */
    default boolean adoptCapture(CaptureState next, String source) {
        return adoptCapture(next, source, null);
    }

    /** As above; {@code rulesHash} is as for {@code setCapture}. */
    boolean adoptCapture(CaptureState next, String source, String rulesHash);

    /** Records in memory, without writing the state file, that the first round of capture reports and its adoption are done (R-PRX-100). */
    void captureRoundDone();

    /**
     * Replaces the controller state with {@code next} only if it is still {@code expected}; returns whether it did.
     * The mode, capture state, route and timeline stay as they are.
     *
     * @throws StateWriteException if the state could not be persisted; the previous controller state then remains (R-PRX-32)
     */
    boolean compareAndSetController(ControllerState expected, ControllerState next);

    /** The persisted routing decisions; {@link DecisionRecord#EMPTY} until the first proposal (R-PRX-157). Staged until T-432. */
    DecisionRecord decisions();

    /**
     * Persists {@code next} as the routing decisions if they are still {@code expected}, before any commit or publication depends on them (R-PRX-157).
     *
     * @return whether they were replaced
     * @throws StateWriteException if they could not be persisted; the previous decisions then remain (R-PRX-32)
     */
    boolean compareAndSetDecisions(DecisionRecord expected, DecisionRecord next);

    /**
     * Replaces the timeline by one entry that records the clearing by {@code by} (R-STA-17).
     *
     * @throws StateWriteException if the state could not be persisted; the previous timeline then remains (R-PRX-32)
     */
    void clearTimeline(String by);

    /** The state could not be written. */
    class StateWriteException extends RuntimeException {
        public StateWriteException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
