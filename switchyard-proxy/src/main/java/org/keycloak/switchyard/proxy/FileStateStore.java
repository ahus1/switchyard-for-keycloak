// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import org.keycloak.switchyard.common.CaptureState;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.Objects;
import java.util.UUID;
import org.jboss.logging.Logger;

/**
 * A {@link StateStore} that persists every change to a state file before it publishes the change (R-PRX-31).
 * The file holds the mode, the desired capture state and the last change, and no queue data, no {@code seqId} and no secret (R-PRX-33).
 */
public final class FileStateStore implements StateStore {

    static final String FILE_NAME = "switchyard-state.json";
    static final int FORMAT_VERSION = 1;

    private static final Logger LOG = Logger.getLogger(FileStateStore.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Path file;
    private final Path temp;
    private final Clock clock;
    private volatile State state;

    private FileStateStore(Path directory, State state, Clock clock, UUID instance) {
        this.file = directory.resolve(FILE_NAME);
        this.temp = directory.resolve(tempName(instance));
        this.state = state;
        this.clock = clock;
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
        if (Files.exists(file)) {
            try {
                state = read(file);
            } catch (IOException | RuntimeException e) {
                throw new IllegalStateException("Cannot read the state file " + file + ": " + e, e);
            }
        } else {
            state = new State(initialMode, null, null, null);
        }
        if (state.capture() == CaptureState.RECORDING) {
            LOG.warnf("The state file %s says that a cluster records; this is expected only after a restart of the single proxy instance, "
                    + "so check that no other proxy instance runs on the same clusters", file);
        }
        return new FileStateStore(dir, state, clock, instance);
    }

    private static State read(Path file) throws IOException {
        JsonNode root = MAPPER.readTree(Files.readAllBytes(file));
        if (root == null || !root.isObject()) {
            throw new IOException("not a JSON object");
        }
        JsonNode version = root.get("formatVersion");
        if (version == null || !version.isInt() || version.intValue() != FORMAT_VERSION) {
            throw new IOException("unknown format version " + version);
        }
        JsonNode capture = root.get("capture");
        JsonNode changedAt = root.get("changedAt");
        JsonNode changedBy = root.get("changedBy");
        return new State(
                Mode.valueOf(requiredText(root, "mode")),
                capture == null || capture.isNull() ? null : CaptureState.valueOf(capture.asText()),
                changedAt == null || changedAt.isNull() ? null : Instant.parse(changedAt.asText()),
                changedBy == null || changedBy.isNull() ? null : changedBy.asText());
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
    public synchronized boolean compareAndSet(Mode expected, Mode next, String source) {
        State before = state;
        if (before.mode() != Objects.requireNonNull(expected)) {
            return false;
        }
        State after = new State(Objects.requireNonNull(next), before.capture(), clock.instant(), source);
        write(after);
        state = after;
        return true;
    }

    @Override
    public synchronized void setCapture(CaptureState next, String source) {
        State before = state;
        State after = new State(before.mode(), Objects.requireNonNull(next), clock.instant(), source);
        write(after);
        state = after;
    }

    @Override
    public synchronized boolean adoptCapture(CaptureState next, String source) {
        if (state.capture() != null) {
            return false;
        }
        setCapture(next, source);
        return true;
    }

    private void write(State value) {
        var node = MAPPER.createObjectNode();
        node.put("formatVersion", FORMAT_VERSION);
        node.put("mode", value.mode().name());
        node.put("capture", value.capture() == null ? null : value.capture().name());
        node.put("changedAt", value.changedAt().toString());
        node.put("changedBy", value.changedBy());
        try {
            byte[] bytes = (MAPPER.writeValueAsString(node) + "\n").getBytes(StandardCharsets.UTF_8);
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException e) {
            throw new StateWriteException("Cannot write the state file " + file + ": " + e, e);
        }
    }
}
