// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import org.keycloak.switchyard.common.CaptureState;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.SimpleFormatter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileStateStoreTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-02T03:04:05Z"), ZoneOffset.UTC);

    @TempDir
    Path dir;

    private Path file() {
        return dir.resolve("switchyard-state.json");
    }

    private static List<Path> tempFiles(Path directory) {
        try (var files = Files.list(directory)) {
            return files.filter(f -> f.getFileName().toString().endsWith(".tmp")).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // R-PRX-51
    @Test
    void twoInstancesOnOneDirectoryNeitherOverwriteNorDeleteTheirTemporaryFiles() throws IOException {
        Path other = Files.writeString(dir.resolve("switchyard-state.json." + UUID.randomUUID() + ".tmp"), "in use by another instance");
        var first = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        var second = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        assertEquals("in use by another instance", Files.readString(other), "the startup probe leaves a foreign temporary file alone");
        assertTrue(first.compareAndSet(Mode.BLUE, Mode.GREEN, "first"));
        assertEquals("in use by another instance", Files.readString(other));
        assertTrue(second.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "second"));
        assertEquals("in use by another instance", Files.readString(other));
        assertEquals(List.of(other), tempFiles(dir));
        assertEquals(Mode.DRAINING_TO_GREEN, FileStateStore.open(dir, Mode.BLUE, CLOCK).current().mode(), "the last rename wins");
    }

    // R-PRX-52
    @Test
    void warnsAtStartWhenTheStateFileSaysAClusterRecords() throws IOException {
        var lines = new ArrayList<String>();
        var logger = java.util.logging.Logger.getLogger(FileStateStore.class.getName());
        var handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                lines.add(record.getLevel() + " " + new SimpleFormatter().formatMessage(record));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(handler);
        try {
            FileStateStore.open(dir, Mode.BLUE, CLOCK);
            assertTrue(lines.isEmpty(), lines.toString());
            Files.writeString(file(), "{\"formatVersion\":1,\"mode\":\"BLUE\",\"capture\":\"SLEEPING\",\"changedAt\":\"2026-01-02T03:04:05Z\",\"changedBy\":\"capture\"}");
            FileStateStore.open(dir, Mode.BLUE, CLOCK);
            assertTrue(lines.isEmpty(), lines.toString());
            Files.writeString(file(), "{\"formatVersion\":1,\"mode\":\"BLUE\",\"capture\":\"RECORDING\",\"changedAt\":\"2026-01-02T03:04:05Z\",\"changedBy\":\"capture\"}");
            FileStateStore.open(dir, Mode.BLUE, CLOCK);
        } finally {
            logger.removeHandler(handler);
        }
        assertEquals(1, lines.size(), lines.toString());
        assertTrue(lines.get(0).startsWith("WARN ") && lines.get(0).contains("expected only after a restart of the single proxy instance"), lines.get(0));
    }

    @Test
    void missingFileStartsInTheInitialModeWithUnknownCapture() {
        Path nested = dir.resolve("a/b");
        var store = FileStateStore.open(nested, Mode.GREEN, CLOCK);
        assertEquals(new StateStore.State(Mode.GREEN, null, null, null), store.current());
        assertTrue(Files.isDirectory(nested));
        assertFalse(Files.exists(nested.resolve("switchyard-state.json")));
        assertTrue(tempFiles(nested).isEmpty());
    }

    @Test
    void adoptsTheCaptureStateOnlyWhileUnknownAndKeepsItAcrossStarts() {
        var store = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        assertTrue(store.adoptCapture(CaptureState.RECORDING, "adoption"));
        assertFalse(store.adoptCapture(CaptureState.SLEEPING, "adoption"));
        store.setCapture(CaptureState.SLEEPING, "capture");
        var restarted = FileStateStore.open(dir, Mode.GREEN, CLOCK);
        assertEquals(new StateStore.State(Mode.BLUE, CaptureState.SLEEPING, CLOCK.instant(), "capture"), restarted.current());
    }

    @Test
    void writesTheFileAtomicallyAndAnotherStartReadsItBack() throws IOException {
        var store = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        assertFalse(store.compareAndSet(Mode.GREEN, Mode.DRAINING_TO_BLUE, "cutover"));
        assertFalse(Files.exists(file()));
        assertTrue(store.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "cutover"));

        JsonNode json = new ObjectMapper().readTree(file().toFile());
        assertEquals(1, json.get("formatVersion").asInt());
        assertEquals("DRAINING_TO_GREEN", json.get("mode").asText());
        assertTrue(json.get("capture").isNull());
        assertEquals("2026-01-02T03:04:05Z", json.get("changedAt").asText());
        assertEquals("cutover", json.get("changedBy").asText());
        assertEquals(5, json.size());
        assertTrue(tempFiles(dir).isEmpty());

        var again = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        assertEquals(store.current(), again.current());
        assertEquals(Mode.DRAINING_TO_GREEN, again.current().mode());
    }

    @Test
    void readsTheDocumentedFormat() throws IOException {
        Files.writeString(file(), "{\"formatVersion\":1,\"mode\":\"GREEN\",\"capture\":\"RECORDING\",\"changedAt\":\"2026-01-02T03:04:05Z\",\"changedBy\":\"capture\"}");
        var state = FileStateStore.open(dir, Mode.BLUE, CLOCK).current();
        assertEquals(new StateStore.State(Mode.GREEN, CaptureState.RECORDING, Instant.parse("2026-01-02T03:04:05Z"), "capture"), state);
    }

    @Test
    void refusesAnUnreadableFile() throws IOException {
        Files.writeString(file(), "{not json");
        var e = assertThrows(IllegalStateException.class, () -> FileStateStore.open(dir, Mode.BLUE, CLOCK));
        assertTrue(e.getMessage().contains(file().toString()), e.getMessage());
    }

    @Test
    void refusesAnUnknownFormatVersion() throws IOException {
        Files.writeString(file(), "{\"formatVersion\":2,\"mode\":\"BLUE\"}");
        var e = assertThrows(IllegalStateException.class, () -> FileStateStore.open(dir, Mode.BLUE, CLOCK));
        assertTrue(e.getMessage().contains(file().toString()) && e.getMessage().contains("format version"), e.getMessage());
    }

    @Test
    void refusesAnUnwritableDirectory() throws IOException {
        Path blocker = Files.writeString(dir.resolve("blocker"), "a file");
        var e = assertThrows(IllegalStateException.class, () -> FileStateStore.open(blocker.resolve("data"), Mode.BLUE, CLOCK));
        assertTrue(e.getMessage().contains("state directory"), e.getMessage());
    }

    @Test
    void failedWriteKeepsThePreviousState() throws IOException {
        var store = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        assertTrue(store.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "cutover"));
        assumeTrue(dir.toFile().setWritable(false));
        try {
            assumeTrue(!Files.isWritable(dir));
            var e = assertThrows(StateStore.StateWriteException.class, () -> store.compareAndSet(Mode.DRAINING_TO_GREEN, Mode.GREEN, "cutover"));
            assertTrue(e.getMessage().contains(file().toString()), e.getMessage());
        } finally {
            dir.toFile().setWritable(true);
        }
        assertEquals(Mode.DRAINING_TO_GREEN, store.current().mode());
        assertEquals("DRAINING_TO_GREEN", new ObjectMapper().readTree(file().toFile()).get("mode").asText());
        assertNull(store.current().capture());
    }
}
