// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SegmentFilesTest {

    private static final int OVERHEAD = 64;

    @TempDir
    Path dir;

    private final SpillCipher cipher = new SpillCipher();

    private static byte[] bytes(int size, int fill) {
        byte[] bytes = new byte[size];
        Arrays.fill(bytes, (byte) fill);
        return bytes;
    }

    private SegmentFiles small(long segmentBytes) {
        return new SegmentFiles(dir, n -> "spill-BLUE-" + n + ".seg", cipher, segmentBytes);
    }

    @Test
    void recordLayout() throws Exception {
        SegmentFiles files = SegmentFiles.segments(dir, "BLUE", cipher);
        byte[] payload = "{\"items\":[]}".getBytes(StandardCharsets.UTF_8);
        assertEquals(OVERHEAD + payload.length, files.append(42, payload));
        files.append(43, payload);

        ByteBuffer raw = ByteBuffer.wrap(Files.readAllBytes(dir.resolve("spill-BLUE-0.seg")));
        assertEquals(2 * (OVERHEAD + payload.length), raw.remaining());
        assertEquals(42, raw.getLong(0));
        assertEquals(0, raw.getLong(8));
        assertEquals(0, raw.getLong(16));
        assertEquals(12 + payload.length + 16, raw.getLong(28));
        byte[] first = new byte[12];
        byte[] second = new byte[12];
        raw.get(36, first);
        raw.get(OVERHEAD + payload.length + 36, second);
        assertFalse(Arrays.equals(first, second));
        assertEquals(ByteBuffer.wrap(first).getInt(0), ByteBuffer.wrap(second).getInt(0));
        assertEquals(1, ByteBuffer.wrap(second).getLong(4) - ByteBuffer.wrap(first).getLong(4));
        assertFalse(new String(raw.array(), StandardCharsets.ISO_8859_1).contains("items"));

        try (SegmentFiles.Reader reader = files.reader()) {
            SegmentFiles.Record record = reader.next();
            assertEquals(42, record.seqId());
            assertArrayEquals(payload, record.payload());
            assertEquals(43, reader.next().seqId());
            assertNull(reader.next());
        }
    }

    @Test
    void readerStopsAtPublishedEnd() throws Exception {
        SegmentFiles files = small(1 << 20);
        try (SegmentFiles.Reader reader = files.reader()) {
            assertNull(reader.next());
            files.append(1, bytes(10, 1));
            long complete = Files.size(dir.resolve("spill-BLUE-0.seg"));
            assertEquals(1, reader.next().seqId());

            // The bytes of a record whose write has not finished: beyond the published end, in part and whole.
            try (FileChannel channel = FileChannel.open(dir.resolve("spill-BLUE-0.seg"), java.nio.file.StandardOpenOption.WRITE)) {
                channel.write(ByteBuffer.wrap(bytes(20, 7)), complete);
            }
            assertNull(reader.next());
            assertEquals(complete + 20, Files.size(dir.resolve("spill-BLUE-0.seg")));
            assertEquals(0, files.unreadBytes());
        }
    }

    @Test
    void segmentsOpenAheadMoveOnAndAreDeletedWhenRead() throws Exception {
        long record = OVERHEAD + 20;
        SegmentFiles files = small(3 * record + 8);
        try (SegmentFiles.Reader reader = files.reader()) {
            files.append(1, bytes(20, 1));
            assertFalse(Files.exists(dir.resolve("spill-BLUE-1.seg")));
            files.append(2, bytes(20, 2));
            assertTrue(Files.exists(dir.resolve("spill-BLUE-1.seg")), "opened once segment 0 passes half");
            assertEquals(0, Files.size(dir.resolve("spill-BLUE-1.seg")));
            files.append(3, bytes(20, 3));
            assertEquals(3 * record, Files.size(dir.resolve("spill-BLUE-0.seg")));
            files.append(4, bytes(20, 4));
            assertEquals(record, Files.size(dir.resolve("spill-BLUE-1.seg")));
            assertEquals(4 * record, files.diskBytes());
            assertEquals(4 * record, files.unreadBytes());

            for (long seqId = 1; seqId <= 3; seqId++) {
                assertEquals(seqId, reader.next().seqId());
                assertTrue(Files.exists(dir.resolve("spill-BLUE-0.seg")));
            }
            assertEquals(4, reader.next().seqId());
            assertFalse(Files.exists(dir.resolve("spill-BLUE-0.seg")), "deleted once read past its end");
            assertEquals(record, files.diskBytes());
            assertEquals(0, files.unreadBytes());
            assertNull(reader.next());
        }
        files.deleteAll();
        try (var listing = Files.list(dir)) {
            assertEquals(0, listing.count());
        }
        assertEquals(0, files.diskBytes());
    }

    // R-PRX-105: a segment whose delete failed stays counted and the writer retries the delete at its next rollover
    @Test
    void aFailedDeleteKeepsTheSegmentCountedAndIsRetriedAtTheNextRollover() throws Exception {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        long record = OVERHEAD + 20;
        SegmentFiles files = small(3 * record + 8);
        try (SegmentFiles.Reader reader = files.reader()) {
            for (int i = 1; i <= 4; i++) {
                files.append(i, bytes(20, i));
            }
            for (int i = 1; i <= 3; i++) {
                assertEquals(i, reader.next().seqId());
            }
            assertTrue(dir.toFile().setWritable(false));
            try {
                assumeTrue(!Files.isWritable(dir), "the directory stays writable, as for a superuser");
                assertEquals(4, reader.next().seqId());
            } finally {
                assertTrue(dir.toFile().setWritable(true));
            }
            assertTrue(Files.exists(dir.resolve("spill-BLUE-0.seg")));
            assertEquals(4 * record, files.diskBytes(), "the segment's bytes stay counted while its file exists");

            files.append(5, bytes(20, 5));
            files.append(6, bytes(20, 6));
            assertEquals(6 * record, files.diskBytes());
            files.append(7, bytes(20, 7));

            assertFalse(Files.exists(dir.resolve("spill-BLUE-0.seg")), "the rollover retried the delete");
            assertEquals(4 * record, files.diskBytes());
        }
        files.deleteAll();
    }

    @Test
    void recordLargerThanASegmentGetsASegmentOfItsOwn() throws Exception {
        SegmentFiles files = small(160);
        try (SegmentFiles.Reader reader = files.reader()) {
            files.append(1, bytes(10, 1));
            files.append(2, bytes(300, 2));
            files.append(3, bytes(10, 3));
            files.append(4, bytes(10, 4));
            assertEquals(OVERHEAD + 10, Files.size(dir.resolve("spill-BLUE-0.seg")));
            assertEquals(OVERHEAD + 300, Files.size(dir.resolve("spill-BLUE-1.seg")));
            assertEquals(2 * (OVERHEAD + 10), Files.size(dir.resolve("spill-BLUE-2.seg")));
            for (int seqId = 1; seqId <= 4; seqId++) {
                SegmentFiles.Record read = reader.next();
                assertEquals(seqId, read.seqId());
                assertEquals(seqId == 2 ? 300 : 10, read.payload().length);
            }
            assertNull(reader.next());
        }
    }

    @Test
    void tamperedRecordIsRefused() throws Exception {
        SegmentFiles files = small(1 << 20);
        files.append(1, bytes(30, 1));
        Path file = dir.resolve("spill-BLUE-0.seg");
        byte[] raw = Files.readAllBytes(file);
        raw[16 + 12 + 5] ^= 1;
        Files.write(file, raw);
        try (SegmentFiles.Reader reader = files.reader()) {
            assertThrows(SpillCorruptException.class, reader::next);
        }
    }

    @Test
    void swappedAndRelabelledRecordsAreRefused() throws Exception {
        SegmentFiles files = small(1 << 20);
        files.append(1, bytes(30, 1));
        files.append(2, bytes(30, 2));
        Path file = dir.resolve("spill-BLUE-0.seg");
        byte[] raw = Files.readAllBytes(file);
        int size = OVERHEAD + 30;

        byte[] swapped = raw.clone();
        int header = SpillCipher.HEADER_BYTES;
        System.arraycopy(raw, size + header, swapped, header, size - header);
        System.arraycopy(raw, header, swapped, size + header, size - header);
        Files.write(file, swapped);
        try (SegmentFiles.Reader reader = files.reader()) {
            assertThrows(SpillCorruptException.class, reader::next);
        }

        byte[] reordered = new byte[raw.length];
        System.arraycopy(raw, size, reordered, 0, size);
        System.arraycopy(raw, 0, reordered, size, size);
        Files.write(file, reordered);
        try (SegmentFiles.Reader reader = files.reader()) {
            assertEquals(2, reader.next().seqId());
            assertThrows(SpillCorruptException.class, reader::next);
        }

        byte[] relabelled = raw.clone();
        ByteBuffer.wrap(relabelled).putLong(0, 2);
        Files.write(file, relabelled);
        try (SegmentFiles.Reader reader = files.reader()) {
            assertThrows(SpillCorruptException.class, reader::next);
        }
    }

    @Test
    void inconsistentHeaderIsRefused() throws Exception {
        SegmentFiles files = small(1 << 20);
        files.append(1, bytes(30, 1));
        Path file = dir.resolve("spill-BLUE-0.seg");
        byte[] raw = Files.readAllBytes(file);
        ByteBuffer.wrap(raw).putLong(SpillCipher.HEADER_BYTES - Long.BYTES, 1_000_000);
        Files.write(file, raw);
        try (SegmentFiles.Reader reader = files.reader()) {
            assertThrows(SpillCorruptException.class, reader::next);
        }
    }

    @Test
    void failedWriteIsTruncatedAndLaterWritesContinue() throws Exception {
        SegmentFiles files = small(1 << 20);
        Path file = dir.resolve("spill-BLUE-0.seg");
        files.append(1, bytes(40, 1));
        long complete = Files.size(file);

        files.channelWrite = (channel, buffer, position) -> {
            ByteBuffer part = buffer.slice(buffer.position(), 25);
            channel.write(part, position);
            throw new IOException("disk full");
        };
        assertThrows(IOException.class, () -> files.append(2, bytes(40, 2)));
        assertEquals(complete, Files.size(file));
        assertEquals(complete, files.unreadBytes());

        files.channelWrite = FileChannel::write;
        files.append(3, bytes(40, 3));
        assertEquals(2 * complete, Files.size(file));
        try (SegmentFiles.Reader reader = files.reader()) {
            assertEquals(1, reader.next().seqId());
            SegmentFiles.Record record = reader.next();
            assertEquals(3, record.seqId());
            assertArrayEquals(bytes(40, 3), record.payload());
            assertNull(reader.next());
        }
    }

    // R-PRX-106, D-280
    @Test
    void peekReturnsTheNextHeaderWithoutMovingOn() throws Exception {
        SegmentFiles files = small(1 << 20);
        Instant accepted = Instant.parse("2026-01-02T03:04:05.123456789Z");
        try (SegmentFiles.Reader reader = files.reader()) {
            assertEquals(Optional.empty(), reader.peek());
            files.append(7, 1234, accepted, bytes(30, 1));
            files.append(8, 99, accepted.plusSeconds(1), bytes(30, 2));
            assertEquals(Optional.of(new SegmentFiles.Header(7, 1234, accepted)), reader.peek());
            assertEquals(Optional.of(new SegmentFiles.Header(7, 1234, accepted)), reader.peek());
            SegmentFiles.Record first = reader.next();
            assertEquals(new SegmentFiles.Header(7, 1234, accepted), first.header());
            assertEquals(Optional.of(new SegmentFiles.Header(8, 99, accepted.plusSeconds(1))), reader.peek());
            assertEquals(8, reader.next().seqId());
            assertEquals(Optional.empty(), reader.peek());
        }
    }

    @Test
    void peekPassesTheEndOfASegment() throws Exception {
        long record = OVERHEAD + 20;
        SegmentFiles files = small(2 * record + 8);
        Instant accepted = Instant.parse("2026-01-02T03:04:05Z");
        try (SegmentFiles.Reader reader = files.reader()) {
            files.append(1, 10, accepted, bytes(20, 1));
            files.append(2, 20, accepted, bytes(20, 2));
            files.append(3, 30, accepted, bytes(20, 3));
            assertEquals(1, reader.next().seqId());
            assertEquals(2, reader.next().seqId());
            assertEquals(Optional.of(new SegmentFiles.Header(3, 30, accepted)), reader.peek());
            assertFalse(Files.exists(dir.resolve("spill-BLUE-0.seg")), "the peek passed the segment that is read completely");
            assertEquals(3, reader.next().seqId());
        }
    }

    @Test
    void peekFindsNothingForARecordThatIsNotCompletelyWritten() throws Exception {
        SegmentFiles files = small(1 << 20);
        files.append(1, 10, Instant.EPOCH, bytes(40, 1));
        files.channelWrite = (channel, buffer, position) -> {
            channel.write(buffer.slice(buffer.position(), 25), position);
            throw new IOException("disk full");
        };
        assertThrows(IOException.class, () -> files.append(2, 10, Instant.EPOCH, bytes(40, 2)));
        try (SegmentFiles.Reader reader = files.reader()) {
            assertEquals(1, reader.next().seqId());
            assertEquals(Optional.empty(), reader.peek());
        }
    }

    @Test
    void aChangedSizeOrTimeInAHeaderFailsTheAuthentication() throws Exception {
        SegmentFiles files = small(1 << 20);
        Path file = dir.resolve("spill-BLUE-0.seg");
        files.append(1, 500, Instant.parse("2026-01-02T03:04:05Z"), bytes(30, 1));
        byte[] raw = Files.readAllBytes(file);
        int[] offsets = {8, 16, 24};
        for (int offset : offsets) {
            byte[] changed = raw.clone();
            changed[offset + 3] ^= 1;
            Files.write(file, changed);
            try (SegmentFiles.Reader reader = files.reader()) {
                assertThrows(SpillCorruptException.class, reader::next, "offset " + offset);
            }
        }
        Files.write(file, raw);
        try (SegmentFiles.Reader reader = files.reader()) {
            assertEquals(1, reader.next().seqId());
        }
    }

    @Test
    void keyFileIsASingleFileReadFromItsStart() throws Exception {
        SegmentFiles keys = SegmentFiles.keyFile(dir, "green", cipher);
        for (long n = 0; n < 5; n++) {
            keys.append(n, bytes(100, (int) n));
        }
        try (SegmentFiles.Reader reader = keys.reader()) {
            for (long n = 0; n < 5; n++) {
                assertEquals(n, reader.next().seqId());
            }
            assertNull(reader.next());
        }
        assertTrue(Files.exists(dir.resolve("keys-green.dat")));
        keys.deleteAll();
        assertFalse(Files.exists(dir.resolve("keys-green.dat")));
    }

    @Test
    void filesAreOwnerOnly() throws Exception {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        SegmentFiles files = small(100);
        files.append(1, bytes(80, 1));
        files.append(2, bytes(80, 2));
        SegmentFiles keys = SegmentFiles.keyFile(dir, "blue", cipher);
        keys.append(1, bytes(8, 1));
        for (String name : new String[] {"spill-BLUE-0.seg", "spill-BLUE-1.seg", "keys-blue.dat"}) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve(name))), name);
        }
    }
}
