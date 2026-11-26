// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import io.quarkus.runtime.Startup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * The directory of the queue's spill files, prepared at start: created owner-only, checked writable, emptied of the files of a previous run, and checked for free space
 * (R-PRX-73, R-PRX-74, R-PRX-81); empty when the spill is off (R-PRX-75).
 */
@Startup
@ApplicationScoped
public class SpillDirectory {

    private static final Logger LOG = Logger.getLogger(SpillDirectory.class);

    static final long MIN_MEMORY_SIZE = 1024;
    static final long SEGMENT_SIZE = SegmentFiles.SEGMENT_BYTES;

    private static final Pattern LEFTOVER = Pattern.compile("spill-(BLUE|GREEN)-\\d+\\.seg|keys-(BLUE|GREEN)\\.dat");
    private static final Pattern KEY_FILE = Pattern.compile("keys-(BLUE|GREEN)\\.dat");
    private static final int RECORD_HEADER = 16;

    private final Path directory;

    @Inject
    SpillDirectory(SwitchyardConfig config) {
        this(config.queue().spillDirectory().orElse(""), config.queue().maxSize().asLongValue(), config.queue().memorySize().asLongValue());
    }

    SpillDirectory(String configured, long maxSize, long memorySize) {
        if (memorySize < MIN_MEMORY_SIZE) {
            String message = "switchyard.queue.memory-size must be at least 1K, not " + memorySize + " bytes; the proxy refuses to start with a smaller value";
            LOG.error(message);
            throw new IllegalStateException(message);
        }
        if (configured.isBlank()) {
            directory = null;
            LOG.infof("The queue spill is off; the queue is bounded by switchyard.queue.memory-size of %d bytes per target", memorySize);
            return;
        }
        directory = Path.of(configured).toAbsolutePath().normalize();
        try {
            prepare(maxSize);
        } catch (IOException | RuntimeException e) {
            String message = "The proxy cannot use the spill directory " + directory + ": " + e + "; the proxy refuses to start, "
                    + "set switchyard.queue.spill-directory to a directory it can write, or to an empty value to turn the spill off";
            LOG.error(message);
            throw new IllegalStateException(message, e);
        }
        LOG.infof("The queue spills to %s: switchyard.queue.memory-size is %d bytes per target and switchyard.queue.max-size is %d bytes",
                directory, memorySize, maxSize);
    }

    /** Whether the queue spills to disk. */
    public boolean enabled() {
        return directory != null;
    }

    /** The absolute spill directory; only with the spill on. */
    public Path directory() {
        if (directory == null) {
            throw new IllegalStateException("The queue spill is off");
        }
        return directory;
    }

    private void prepare(long maxSize) throws IOException {
        if (!Files.isDirectory(directory)) {
            try {
                Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            } catch (UnsupportedOperationException e) {
                Files.createDirectories(directory);
            }
        }
        Path probe = directory.resolve(".probe-" + UUID.randomUUID());
        Files.write(probe, new byte[] {0});
        Files.delete(probe);

        deleteLeftovers();

        long needed = saturatedAdd(maxSize, 2 * SEGMENT_SIZE);
        long usable = Files.getFileStore(directory).getUsableSpace();
        if (usable < needed) {
            LOG.warnf("The spill directory %s has %d bytes of free space, below the %d bytes needed for switchyard.queue.max-size and two segments of %d bytes; "
                    + "the proxy starts, and a full disk fails the writes of the spill", directory, usable, needed, SEGMENT_SIZE);
        }
    }

    private void deleteLeftovers() throws IOException {
        List<Path> leftovers = new ArrayList<>();
        try (var files = Files.list(directory)) {
            files.filter(f -> LEFTOVER.matcher(f.getFileName().toString()).matches()).forEach(leftovers::add);
        }
        if (leftovers.isEmpty()) {
            return;
        }
        long keys = 0;
        for (Path file : leftovers) {
            if (KEY_FILE.matcher(file.getFileName().toString()).matches()) {
                keys += countRecords(file);
            }
        }
        for (Path file : leftovers) {
            Files.delete(file);
        }
        LOG.warnf("Deleted %d spill files of a previous run from %s, with %d parked keys among them; the changes they stood for are lost, "
                + "so run a resync of the affected users and sessions, or clone that cluster again", leftovers.size(), directory, keys);
    }

    /** Walks the headers of a file's records (sequence number, length of the rest) without decrypting them; a truncated record ends the count. */
    static long countRecords(Path file) throws IOException {
        long size = Files.size(file);
        long position = 0;
        long count = 0;
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            while (size - position >= RECORD_HEADER) {
                in.readLong();
                long length = in.readLong();
                position += RECORD_HEADER;
                if (length < 0 || length > size - position) {
                    break;
                }
                in.skipNBytes(length);
                position += length;
                count++;
            }
        } catch (EOFException e) {
            // a truncated record ends the count
        }
        return count;
    }

    private static long saturatedAdd(long a, long b) {
        long sum = a + b;
        return sum < 0 ? Long.MAX_VALUE : sum;
    }
}
