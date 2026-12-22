// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.RoutingDecision;
import org.keycloak.switchyard.proxy.common.Mode;

/**
 * A {@link StateStore} that persists every change to a state file before it publishes the change (R-PRX-31).
 * The file holds the mode, the desired capture state, the last change, the time of the last capture change, the drain's deadline and the timeline,
 * and no queue data, no {@code seqId} and no secret (R-PRX-33).
 * It also holds {@code running}, true from a start to a graceful stop, so the next start knows whether the last stop was graceful (D-199),
 * and {@code route}, the route of replication that the operator chose, which a file without it reads as {@code proxy} (R-PRX-110).
 * Format version 1, which has none of the last three, is read with an empty timeline and written as version 3 at the next change (R-PRX-42).
 * Format version 3 adds {@code controller}: the desired-state version, pending capture, return barrier, counter high-water marks and membership (D-312).
 * Every write uses version 3, also with an empty controller state; a file of version 1 or 2 is read with an empty controller state.
 * A version 3 file without a well-formed controller state refuses the start rather than reset the membership (R-PRX-30).
 * Format version 4 adds {@code decisions}, the routing decisions that the controller persists before it commits them (R-PRX-157).
 * A write uses version 4 only once there are decisions, so a file without them stays readable by a release before them;
 * a file of version 3 or less is read without decisions, and a version 4 file with malformed decisions refuses the start (R-PRX-30).
 */
public final class FileStateStore implements StateStore {

    static final String FILE_NAME = "switchyard-state.json";
    static final int FORMAT_VERSION = 4;

    /** The version of a file without decisions, which a release before them still reads. */
    static final int FORMAT_VERSION_WITHOUT_DECISIONS = 3;

    private static final Logger LOG = Logger.getLogger(FileStateStore.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Path file;
    private final Path temp;
    private final Clock clock;
    private final FileWriter writer;
    private final boolean lastStopGraceful;
    private volatile State state;
    private volatile DecisionRecord decisions;
    private volatile boolean running;

    private FileStateStore(Path directory, State state, DecisionRecord decisions, Clock clock, UUID instance, boolean lastStopGraceful,
            FileWriter writer) {
        this.file = directory.resolve(FILE_NAME);
        this.temp = directory.resolve(tempName(instance));
        this.state = state;
        this.decisions = decisions;
        this.clock = clock;
        this.lastStopGraceful = lastStopGraceful;
        this.writer = writer;
    }

    private static String tempName(UUID instance) {
        return FILE_NAME + "." + instance + ".tmp";
    }

    /**
     * Prepares the state directory, probes that it is writable, and reads the state file if there is one (R-PRX-28 … R-PRX-30, R-PRX-34).
     *
     * @throws IllegalStateException with the file or directory and the cause if the proxy must not start
     */
    public static FileStateStore open(Path directory, Mode initialMode, Clock clock) {
        return open(directory, initialMode, clock, FileStateStore::syncAndRename);
    }

    static FileStateStore open(Path directory, Mode initialMode, Clock clock, FileWriter writer) {
        Path dir = directory.toAbsolutePath();
        UUID instance = UUID.randomUUID();
        Path temp = dir.resolve(tempName(instance));
        try {
            Files.createDirectories(dir);
            Files.writeString(temp, "probe");
            Files.delete(temp);
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("Cannot use the state directory " + dir + ": " + e, e);
        }
        Path file = dir.resolve(FILE_NAME);
        State state;
        DecisionRecord decisions = DecisionRecord.EMPTY;
        boolean gracefulStop = true;
        if (Files.exists(file)) {
            try {
                state = read(file);
                JsonNode root = MAPPER.readTree(Files.readAllBytes(file));
                if (root.path("formatVersion").intValue() >= 4) {
                    decisions = readDecisions(root.get("decisions"));
                }
                // A file without the field comes from a release before it; that start must not claim a crash
                gracefulStop = !root.path("running").asBoolean(false);
            } catch (IOException | RuntimeException e) {
                throw new IllegalStateException("Cannot read the state file " + file + ": " + e, e);
            }
        } else {
            state = new State(initialMode, null, null, null);
        }
        if (state.capture() == CaptureState.RECORDING) {
            LOG.infof("The state file %s says that a cluster records; this is expected after a restart of the single controller, "
                    + "so check that no other controller runs on the same clusters", file);
        }
        return new FileStateStore(dir, state, decisions, clock, instance, gracefulStop, writer);
    }

    private static State read(Path file) throws IOException {
        JsonNode root = MAPPER.readTree(Files.readAllBytes(file));
        if (root == null || !root.isObject()) {
            throw new IOException("not a JSON object");
        }
        JsonNode version = root.get("formatVersion");
        if (version == null || !version.isInt() || version.intValue() < 1 || version.intValue() > FORMAT_VERSION) {
            throw new IOException("unknown format version " + version);
        }
        CaptureState capture = optional(root, "capture") == null ? null : CaptureState.valueOf(optional(root, "capture"));
        String changedAt = optional(root, "changedAt");
        String captureChangedAt = optional(root, "captureChangedAt");
        if (version.intValue() == 1 && capture != null) {
            // Version 1 did not keep it; the last change is the best known time, at worst a later one than the capture change
            captureChangedAt = changedAt;
        }
        String deadline = optional(root, "drainDeadline");
        return new State(
                Mode.valueOf(requiredText(root, "mode")),
                capture,
                changedAt == null ? null : Instant.parse(changedAt),
                optional(root, "changedBy"),
                captureChangedAt == null ? null : Instant.parse(captureChangedAt),
                deadline == null ? null : Instant.parse(deadline),
                readTimeline(root.get("timeline")),
                false,
                CaptureRoute.fromWireValue(optional(root, "route")),
                version.intValue() < 3 ? ControllerState.EMPTY : readController(root.get("controller")));
    }

    /** Reads the controller state strictly: a missing or malformed field fails the start, never reads as zero or empty (R-PRX-30). */
    private static ControllerState readController(JsonNode node) throws IOException {
        if (node == null || !node.isObject()) {
            throw new IOException("missing or malformed controller");
        }
        JsonNode memberNodes = node.get("members");
        if (memberNodes == null || !memberNodes.isArray()) {
            throw new IOException("missing or malformed controller members");
        }
        var members = new LinkedHashMap<String, ControllerState.Member>();
        for (JsonNode m : memberNodes) {
            if (!m.isObject()) {
                throw new IOException("malformed member");
            }
            JsonNode priorNodes = m.get("priorIncarnations");
            if (priorNodes == null || !priorNodes.isArray()) {
                throw new IOException("missing or malformed priorIncarnations");
            }
            var prior = new ArrayList<String>();
            for (JsonNode p : priorNodes) {
                if (!p.isTextual()) {
                    throw new IOException("malformed prior incarnation");
                }
                prior.add(p.asText());
            }
            String instanceId = requiredText(m, "instanceId");
            var member = new ControllerState.Member(instanceId, requiredText(m, "incarnationId"), requiredCount(m, "registrationCounter"),
                    ControllerState.MemberState.valueOf(requiredText(m, "state")), prior);
            if (members.put(instanceId, member) != null) {
                throw new IOException("duplicate member " + instanceId);
            }
        }
        return new ControllerState(requiredCount(node, "desiredVersion"), readPending(node.get("pendingCapture")), readBarrier(node.get("returnBarrier")),
                requiredCount(node, "counterHighWater"), requiredCount(node, "sessionHighWater"), members,
                node.has("releaseVersion") ? requiredCount(node, "releaseVersion") : 0);
    }

    /** Reads the decisions strictly: malformed decisions fail the start, as reading them as none could reuse a generation (R-PRX-30). */
    private static DecisionRecord readDecisions(JsonNode node) throws IOException {
        if (node == null || !node.isObject()) {
            throw new IOException("missing or malformed decisions");
        }
        try {
            RoutingDecision committed = readDecision(node.get("committed"));
            ClusterName committedAt = node.hasNonNull("committedAt") ? ClusterName.valueOf(requiredText(node, "committedAt")) : null;
            DecisionRecord.Proposal proposal = null;
            JsonNode p = node.get("proposal");
            if (p != null && !p.isNull()) {
                if (!p.isObject()) {
                    throw new IOException("malformed proposal");
                }
                proposal = new DecisionRecord.Proposal(requiredText(p, "operationId"), DecisionRecord.Kind.valueOf(requiredText(p, "kind")),
                        readDecision(p.get("decision")), ClusterName.valueOf(requiredText(p, "site")));
                if (proposal.decision() == null) {
                    throw new IOException("missing proposal decision");
                }
            }
            return new DecisionRecord(committed, committedAt, requiredCount(node, "attempted"), proposal);
        } catch (IllegalArgumentException e) {
            throw new IOException("malformed decisions: " + e.getMessage(), e);
        }
    }

    private static RoutingDecision readDecision(JsonNode node) throws IOException {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw new IOException("malformed decision");
        }
        RoutingDecision decision = MAPPER.treeToValue(node, RoutingDecision.class);
        if (decision.generation() < 1 || decision.destination() == null || decision.captureState() == null) {
            throw new IOException("a decision needs a positive generation, a destination and a capture state");
        }
        return decision;
    }

    private static ControllerState.PendingCapture readPending(JsonNode node) throws IOException {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw new IOException("malformed pendingCapture");
        }
        return new ControllerState.PendingCapture(CaptureState.valueOf(requiredText(node, "target")), requiredCount(node, "version"),
                Instant.parse(requiredText(node, "requestedAt")), optionalText(node, "by"));
    }

    private static ControllerState.ReturnBarrier readBarrier(JsonNode node) throws IOException {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw new IOException("malformed returnBarrier");
        }
        return new ControllerState.ReturnBarrier(requiredCount(node, "version"), Instant.parse(requiredText(node, "at")), optionalText(node, "by"));
    }

    private static long requiredCount(JsonNode root, String name) throws IOException {
        JsonNode node = root.get(name);
        if (node == null || !node.isIntegralNumber() || !node.canConvertToLong() || node.longValue() < 0) {
            throw new IOException("missing or malformed " + name);
        }
        return node.longValue();
    }

    private static String optionalText(JsonNode root, String name) throws IOException {
        JsonNode node = root.get(name);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            throw new IOException("malformed " + name);
        }
        return node.asText();
    }

    private static String optional(JsonNode root, String name) {
        JsonNode node = root.get(name);
        return node == null || node.isNull() ? null : node.asText();
    }

    private static Timeline readTimeline(JsonNode node) throws IOException {
        if (node == null || node.isNull()) {
            return Timeline.empty();
        }
        var entries = new ArrayList<Timeline.Entry>();
        for (JsonNode e : node.path("entries")) {
            Map<ClusterName, Timeline.Counters> counters = null;
            if (e.hasNonNull("counters")) {
                counters = new EnumMap<>(ClusterName.class);
                for (ClusterName cluster : ClusterName.values()) {
                    JsonNode c = e.get("counters").get(cluster.name());
                    if (c != null) {
                        counters.put(cluster, new Timeline.Counters(c.path("pending").asLong(), c.path("delivered").asLong(),
                                c.path("failed").asLong(), c.path("rejected").asLong()));
                    }
                }
            }
            entries.add(new Timeline.Entry(Instant.parse(requiredText(e, "at")), Timeline.Kind.valueOf(requiredText(e, "kind")),
                    optional(e, "from"), optional(e, "to"), optional(e, "by"),
                    e.hasNonNull("drainMillis") ? e.get("drainMillis").asLong() : null, counters,
                    optional(e, "deadline") == null ? null : Instant.parse(optional(e, "deadline")),
                    e.hasNonNull("forcedPending") ? e.get("forcedPending").asLong() : null,
                    e.hasNonNull("pendingBatches") ? e.get("pendingBatches").asLong() : null,
                    optional(e, "rulesHash"), optional(e, "version"),
                    e.hasNonNull("lastStopGraceful") ? e.get("lastStopGraceful").asBoolean() : null));
        }
        return new Timeline(entries, node.path("dropped").asLong());
    }

    private static String requiredText(JsonNode root, String name) throws IOException {
        JsonNode node = root.get(name);
        if (node == null || !node.isTextual()) {
            throw new IOException("missing " + name);
        }
        return node.asText();
    }

    @Override
    public State current() {
        return state;
    }

    @Override
    public synchronized boolean compareAndSet(Mode expected, Mode next, String source, String by, Map<ClusterName, Timeline.Counters> counters,
            Instant drainDeadline, Long forcedPending) {
        State before = state;
        if (before.mode() != Objects.requireNonNull(expected)) {
            return false;
        }
        State after = before.withMode(Objects.requireNonNull(next), clock.instant(), source, by, counters, drainDeadline, forcedPending);
        write(after);
        state = after;
        return true;
    }

    @Override
    public synchronized boolean returnFromDrain(Mode expected, Mode next, String source, String by, Map<ClusterName, Timeline.Counters> counters) {
        StateStore.requireReturn(Objects.requireNonNull(expected), Objects.requireNonNull(next));
        State before = state;
        if (before.mode() != expected) {
            return false;
        }
        State after = before.withReturn(next, clock.instant(), source, by, counters);
        write(after);
        state = after;
        return true;
    }

    @Override
    public synchronized boolean moveDrainDeadline(Mode expected, Instant deadline, String source, String by, Long forcedPending) {
        State before = state;
        if (before.mode() != Objects.requireNonNull(expected) || !before.mode().draining()) {
            return false;
        }
        State after = before.withDeadline(clock.instant(), Objects.requireNonNull(deadline), source, by, forcedPending);
        write(after);
        state = after;
        return true;
    }

    @Override
    public synchronized boolean recordClosing(Mode expected, String by) {
        State before = state;
        if (before.mode() != Objects.requireNonNull(expected) || !before.mode().draining() || before.closingRecorded()) {
            return false;
        }
        State after = before.withClosing(clock.instant(), by);
        write(after);
        state = after;
        return true;
    }

    @Override
    public synchronized void recordRefusal(Mode requested, String by, long pendingBatches) {
        State after = state.withRefusal(clock.instant(), Objects.requireNonNull(requested), by, pendingBatches);
        write(after);
        state = after;
    }

    @Override
    public synchronized void setCapture(CaptureState next, String source, String by, String rulesHash) {
        State after = state.withCapture(Objects.requireNonNull(next), clock.instant(), source, by, rulesHash);
        write(after);
        state = after;
    }

    @Override
    public synchronized void setRoute(CaptureRoute next) {
        State after = state.withRoute(Objects.requireNonNull(next));
        write(after);
        state = after;
    }

    @Override
    public synchronized boolean recordRules(String hash, String by) {
        if (Objects.equals(state.lastRulesHash(), hash)) {
            return false;
        }
        State after = state.withRules(clock.instant(), hash, by);
        write(after);
        state = after;
        return true;
    }

    @Override
    public synchronized void recordStart(String version, String rulesHash) {
        running = true;
        State after = state.withStart(clock.instant(), version, rulesHash, lastStopGraceful);
        write(after);
        state = after;
    }

    @Override
    public synchronized void recordStop(Map<ClusterName, Timeline.Counters> counters) {
        running = false;
        State after = state.withStop(clock.instant(), counters);
        write(after);
        state = after;
    }

    @Override
    public boolean lastStopGraceful() {
        return lastStopGraceful;
    }

    @Override
    public synchronized boolean adoptCapture(CaptureState next, String source, String rulesHash) {
        if (state.capture() != null) {
            return false;
        }
        setCapture(next, source, source, rulesHash);
        return true;
    }

    @Override
    public synchronized void captureRoundDone() {
        state = state.withCaptureRoundDone();
    }

    @Override
    public synchronized boolean compareAndSetController(ControllerState expected, ControllerState next) {
        State before = state;
        if (!before.controller().equals(Objects.requireNonNull(expected))) {
            return false;
        }
        State after = before.withController(Objects.requireNonNull(next));
        write(after);
        state = after;
        return true;
    }

    @Override
    public DecisionRecord decisions() {
        return decisions;
    }

    @Override
    public synchronized boolean compareAndSetDecisions(DecisionRecord expected, DecisionRecord next) {
        if (!decisions.equals(Objects.requireNonNull(expected))) {
            return false;
        }
        write(state, Objects.requireNonNull(next));
        decisions = next;
        return true;
    }

    @Override
    public synchronized void clearTimeline(String by) {
        State after = state.cleared(clock.instant(), by);
        write(after);
        state = after;
    }

    private static void writeController(com.fasterxml.jackson.databind.node.ObjectNode node, ControllerState value) {
        node.put("desiredVersion", value.desiredVersion());
        node.put("counterHighWater", value.counterHighWater());
        node.put("sessionHighWater", value.sessionHighWater());
        if (value.releaseVersion() > 0) {
            node.put("releaseVersion", value.releaseVersion());
        }
        if (value.pendingCapture() != null) {
            var p = node.putObject("pendingCapture");
            p.put("target", value.pendingCapture().target().name());
            p.put("version", value.pendingCapture().version());
            p.put("requestedAt", value.pendingCapture().requestedAt().toString());
            if (value.pendingCapture().by() != null) {
                p.put("by", value.pendingCapture().by());
            }
        }
        if (value.returnBarrier() != null) {
            var b = node.putObject("returnBarrier");
            b.put("version", value.returnBarrier().version());
            b.put("at", value.returnBarrier().at().toString());
            if (value.returnBarrier().by() != null) {
                b.put("by", value.returnBarrier().by());
            }
        }
        var members = node.putArray("members");
        for (ControllerState.Member member : value.members().values()) {
            var m = members.addObject();
            m.put("instanceId", member.instanceId());
            m.put("incarnationId", member.incarnationId());
            m.put("registrationCounter", member.registrationCounter());
            m.put("state", member.state().name());
            var prior = m.putArray("priorIncarnations");
            member.priorIncarnations().forEach(prior::add);
        }
    }

    private void write(State value) {
        write(value, decisions);
    }

    private void write(State value, DecisionRecord routing) {
        var node = MAPPER.createObjectNode();
        node.put("formatVersion", routing.equals(DecisionRecord.EMPTY) ? FORMAT_VERSION_WITHOUT_DECISIONS : FORMAT_VERSION);
        node.put("mode", value.mode().name());
        node.put("capture", value.capture() == null ? null : value.capture().name());
        node.put("changedAt", value.changedAt() == null ? null : value.changedAt().toString());
        node.put("changedBy", value.changedBy());
        node.put("captureChangedAt", value.captureChangedAt() == null ? null : value.captureChangedAt().toString());
        node.put("drainDeadline", value.drainDeadline() == null ? null : value.drainDeadline().toString());
        node.put("running", running);
        node.put("route", value.route().wireValue());
        var timeline = node.putObject("timeline");
        var entries = timeline.putArray("entries");
        for (Timeline.Entry entry : value.timeline().entries()) {
            var e = entries.addObject();
            e.put("at", entry.at().toString());
            e.put("kind", entry.kind().name());
            if (entry.from() != null) {
                e.put("from", entry.from());
            }
            if (entry.to() != null) {
                e.put("to", entry.to());
            }
            if (entry.by() != null) {
                e.put("by", entry.by());
            }
            if (entry.drainMillis() != null) {
                e.put("drainMillis", entry.drainMillis());
            }
            if (entry.deadline() != null) {
                e.put("deadline", entry.deadline().toString());
            }
            if (entry.forcedPending() != null) {
                e.put("forcedPending", entry.forcedPending());
            }
            if (entry.pendingBatches() != null) {
                e.put("pendingBatches", entry.pendingBatches());
            }
            if (entry.rulesHash() != null) {
                e.put("rulesHash", entry.rulesHash());
            }
            if (entry.version() != null) {
                e.put("version", entry.version());
            }
            if (entry.lastStopGraceful() != null) {
                e.put("lastStopGraceful", entry.lastStopGraceful());
            }
            if (entry.counters() != null) {
                var counters = e.putObject("counters");
                entry.counters().forEach((cluster, c) -> counters.putObject(cluster.name())
                        .put("pending", c.pending()).put("delivered", c.delivered()).put("failed", c.failed()).put("rejected", c.rejected()));
            }
        }
        timeline.put("dropped", value.timeline().dropped());
        writeController(node.putObject("controller"), value.controller());
        if (!routing.equals(DecisionRecord.EMPTY)) {
            var d = node.putObject("decisions");
            if (routing.committed() != null) {
                d.set("committed", MAPPER.valueToTree(routing.committed()));
                d.put("committedAt", routing.committedAt().name());
            }
            d.put("attempted", routing.attempted());
            if (routing.proposal() != null) {
                var p = d.putObject("proposal");
                p.put("operationId", routing.proposal().operationId());
                p.put("kind", routing.proposal().kind().name());
                p.set("decision", MAPPER.valueToTree(routing.proposal().decision()));
                p.put("site", routing.proposal().site().name());
            }
        }
        try {
            byte[] bytes = (MAPPER.writeValueAsString(node) + "\n").getBytes(StandardCharsets.UTF_8);
            writer.replace(temp, file, bytes);
        } catch (IOException | RuntimeException e) {
            throw new StateWriteException("Cannot write the state file " + file + ": " + e, e);
        }
    }

    /** Replaces the state file by {@code bytes}, so that a reader sees the old or the new file and never a partial one; a seam for tests of failed writes. */
    @FunctionalInterface
    interface FileWriter {
        void replace(Path temp, Path file, byte[] bytes) throws IOException;
    }

    static void syncAndRename(Path temp, Path file, byte[] bytes) throws IOException {
        try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        }
        Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
}
