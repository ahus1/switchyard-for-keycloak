// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongFunction;
import javax.crypto.Cipher;

import org.jboss.logging.Logger;

/**
 * The encrypted record files of one target's spill: {@code spill-<target>-<n>.seg}, or for a cluster's parked keys the single file
 * {@code keys-<cluster>.dat} (R-PRX-68, R-PRX-71, D-222, D-225).
 * One writer thread calls {@link #append}, one reader thread uses {@link #reader()}; the two share only the published end, the byte counters and the set of
 * existing segments.
 * <p>
 * The writer encrypts each record into one buffer, writes it with {@code FileChannel.write} until the buffer is empty, without {@code force}, and then
 * publishes the end of the last complete record, so the reader never sees a partial record (R-PRX-69, R-PRX-70).
 * It opens segment {@code n+1} when segment {@code n} passes half its size and moves to it when a record would pass the end of {@code n}; a record larger
 * than a whole segment goes into a segment of its own.
 * A failed write truncates the segment to the end of its last complete record (R-PRX-79).
 * The reader deletes a segment once it has read past its end.
 * The key file is the same class with a single segment that never ends: append-only, read from its start, deleted as a whole with {@link #deleteAll()}.
 * A new episode of spilling uses a new instance, as {@code CREATE_NEW} refuses an existing file.
 */
public final class SegmentFiles {

    private static final Logger LOG = Logger.getLogger(SegmentFiles.class);

    static final long SEGMENT_BYTES = 64L * 1024 * 1024;

    private static final FileAttribute<?> OWNER_ONLY = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
    private static final boolean POSIX = FileSystems.getDefault().supportedFileAttributeViews().contains("posix");

    /** One decrypted record. */
    public record Record(long seqId, byte[] payload) {
    }

    /** The end of the last complete record: a segment number and an offset in it. */
    record End(long segment, long offset) {
    }

    /** Seam for tests: the write of one buffer at a position. */
    @FunctionalInterface
    interface ChannelWrite {
        int write(FileChannel channel, ByteBuffer buffer, long position) throws IOException;
    }

    private final Path directory;
    private final LongFunction<String> naming;
    private final SpillCipher spillCipher;
    private final long segmentBytes;
    private final Set<Long> existing = ConcurrentHashMap.newKeySet();
    private final Map<Long, Long> sizes = new ConcurrentHashMap<>();
    // segments the reader has read to their end whose delete failed; they stay in the counts until a retry succeeds
    private final Set<Long> undeleted = ConcurrentHashMap.newKeySet();
    private final Cipher writerCipher;
    private final AtomicLong readBytes = new AtomicLong();

    private volatile End published;
    private volatile long writtenBytes;
    ChannelWrite channelWrite = FileChannel::write;

    private final long firstSegment;

    // Writer thread only, but read by whoever ends the episode.
    private volatile long writeSegment;
    private long writeOffset;
    private FileChannel writeChannel;
    private FileChannel aheadChannel;

    SegmentFiles(Path directory, LongFunction<String> naming, SpillCipher spillCipher, long segmentBytes) {
        this(directory, naming, spillCipher, segmentBytes, 0);
    }

    SegmentFiles(Path directory, LongFunction<String> naming, SpillCipher spillCipher, long segmentBytes, long firstSegment) {
        this.firstSegment = firstSegment;
        this.writeSegment = firstSegment;
        this.published = new End(firstSegment, 0);
        this.directory = directory;
        this.naming = naming;
        this.spillCipher = spillCipher;
        this.segmentBytes = segmentBytes;
        this.writerCipher = spillCipher.newCipher();
    }

    /** The segments {@code spill-<target>-<n>.seg} of 64 MiB. */
    public static SegmentFiles segments(Path directory, String target, SpillCipher cipher) {
        return segments(directory, target, cipher, 0);
    }

    /** The segments, numbered from {@code firstSegment}, so that a later run of a target never meets the files of an earlier one that are not yet deleted. */
    public static SegmentFiles segments(Path directory, String target, SpillCipher cipher, long firstSegment) {
        return new SegmentFiles(directory, n -> "spill-" + target + "-" + n + ".seg", cipher, SEGMENT_BYTES, firstSegment);
    }

    /** The number after every segment this instance has used or opened ahead; the writer must be idle. */
    long nextFreeSegment() {
        long highest = writeSegment;
        for (long segment : existing) {
            highest = Math.max(highest, segment);
        }
        return highest + 1;
    }

    /** The single file {@code keys-<cluster>.dat}. */
    public static SegmentFiles keyFile(Path directory, String cluster, SpillCipher cipher) {
        return new SegmentFiles(directory, n -> "keys-" + cluster + ".dat", cipher, Long.MAX_VALUE);
    }

    /**
     * Appends one record, called by the writer thread only.
     * On an {@link IOException} the segment is truncated to its last complete record and the published end is unchanged, so the caller counts the batch as
     * failed and may append again.
     *
     * @return the size of the record in bytes
     */
    public long append(long seqId, byte[] payload) throws IOException {
        ByteBuffer record = spillCipher.seal(writerCipher, seqId, payload);
        int size = record.remaining();
        if (writeChannel == null) {
            writeChannel = open(writeSegment);
        } else if (writeOffset > 0 && writeOffset + size > segmentBytes) {
            moveToNext();
        }
        try {
            long position = writeOffset;
            while (record.hasRemaining()) {
                position += channelWrite.write(writeChannel, record, position);
            }
        } catch (IOException e) {
            try {
                writeChannel.truncate(writeOffset);
            } catch (IOException truncation) {
                e.addSuppressed(truncation);
            }
            throw e;
        }
        writeOffset += size;
        writtenBytes += size;
        sizes.merge(writeSegment, (long) size, Long::sum);
        published = new End(writeSegment, writeOffset);
        if (aheadChannel == null && writeOffset > segmentBytes / 2) {
            try {
                aheadChannel = open(writeSegment + 1);
            } catch (IOException e) {
                // moveToNext opens it again when it is needed, and fails the batch then
            }
        }
        return size;
    }

    private void moveToNext() throws IOException {
        FileChannel next = aheadChannel != null ? aheadChannel : open(writeSegment + 1);
        aheadChannel = null;
        retryDeletes();
        writeChannel.close();
        writeChannel = next;
        writeSegment++;
        writeOffset = 0;
        published = new End(writeSegment, 0);
    }

    private FileChannel open(long segment) throws IOException {
        Path path = directory.resolve(naming.apply(segment));
        FileChannel channel = POSIX
                ? FileChannel.open(path, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), OWNER_ONLY)
                : FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        existing.add(segment);
        return channel;
    }

    /** A reader with its own cipher and position, for the one reader thread. */
    public Reader reader() {
        return new Reader();
    }

    /** The bytes of the existing segments on disk, from counters, so it reads no file and may be called under a lock. */
    public long diskBytes() {
        long sum = 0;
        for (long size : sizes.values()) {
            sum += size;
        }
        return sum;
    }

    /** The bytes of complete records written and not yet read. */
    public long unreadBytes() {
        return Math.max(0, writtenBytes - readBytes.get());
    }

    /**
     * Closes the writer's files and deletes every segment, for a purge, a lost spill or the shutdown.
     * The writer and reader threads must have stopped; a reader releases its file with {@link Reader#close()}.
     */
    public void deleteAll() {
        closeQuietly(writeChannel);
        closeQuietly(aheadChannel);
        writeChannel = null;
        aheadChannel = null;
        for (long segment : existing) {
            deleteQuietly(segment);
        }
    }

    private Path path(long segment) {
        return directory.resolve(naming.apply(segment));
    }

    private boolean deleteQuietly(long segment) {
        try {
            Files.deleteIfExists(path(segment));
        } catch (IOException e) {
            return false;
        }
        existing.remove(segment);
        sizes.remove(segment);
        undeleted.remove(segment);
        return true;
    }

    /** Deletes a segment the reader has finished, and keeps it for a retry at the writer's next rollover when the delete fails. */
    private void deleteRead(long segment) {
        if (!deleteQuietly(segment) && undeleted.add(segment)) {
            LOG.warnf("The spill segment %s was read completely but could not be deleted; its bytes stay counted and the delete is retried", naming.apply(segment));
        }
    }

    private void retryDeletes() {
        for (long segment : undeleted) {
            deleteQuietly(segment);
        }
    }

    private static void closeQuietly(FileChannel channel) {
        if (channel != null) {
            try {
                channel.close();
            } catch (IOException e) {
                // nothing to recover
            }
        }
    }

    /** Reads records in order up to the published end (R-PRX-70). */
    public final class Reader implements AutoCloseable {

        private final Cipher cipher = spillCipher.newCipher();
        private long segment = firstSegment;
        private long offset;
        private long lastSeqId = Long.MIN_VALUE;
        private FileChannel channel;

        private Reader() {
        }

        /**
         * The next complete record, or {@code null} when the reader has caught up with the published end.
         *
         * @throws SpillCorruptException when the record cannot be read or decrypted; the reader must not be used afterwards
         */
        public Record next() throws SpillCorruptException {
            End end = published;
            while (true) {
                long limit;
                try {
                    if (segment == end.segment() && offset >= end.offset()) {
                        return null;
                    }
                    if (channel == null) {
                        channel = FileChannel.open(path(segment), StandardOpenOption.READ);
                    }
                    if (segment < end.segment()) {
                        limit = channel.size();
                        if (offset >= limit) {
                            closeQuietly(channel);
                            channel = null;
                            deleteRead(segment);
                            segment++;
                            offset = 0;
                            continue;
                        }
                    } else {
                        limit = end.offset();
                    }
                    return read(limit);
                } catch (IOException e) {
                    throw new SpillCorruptException("Segment " + segment + " at " + offset + " could not be read", e);
                }
            }
        }

        private Record read(long limit) throws IOException, SpillCorruptException {
            ByteBuffer header = ByteBuffer.allocate(SpillCipher.HEADER_BYTES);
            fill(header, offset);
            long seqId = header.getLong(0);
            long length = header.getLong(Long.BYTES);
            long recordEnd = offset + SpillCipher.HEADER_BYTES + length;
            if (length < SpillCipher.NONCE_BYTES + SpillCipher.TAG_BYTES || recordEnd < 0 || recordEnd > limit) {
                throw new SpillCorruptException("The record at " + offset + " of segment " + segment + " has the length " + length
                        + " where " + (limit - offset - SpillCipher.HEADER_BYTES) + " bytes remain");
            }
            ByteBuffer rest = ByteBuffer.allocate((int) length);
            fill(rest, offset + SpillCipher.HEADER_BYTES);
            byte[] payload = spillCipher.open(cipher, seqId, rest.array());
            // the writer appends in ascending order, so a record out of order was moved whole, header included
            if (seqId <= lastSeqId) {
                throw new SpillCorruptException("The record at " + offset + " of segment " + segment + " has the seqId " + seqId + " after " + lastSeqId);
            }
            lastSeqId = seqId;
            offset = recordEnd;
            readBytes.addAndGet(SpillCipher.HEADER_BYTES + length);
            return new Record(seqId, payload);
        }

        private void fill(ByteBuffer buffer, long position) throws IOException, SpillCorruptException {
            while (buffer.hasRemaining()) {
                int read = channel.read(buffer, position + buffer.position());
                if (read < 0) {
                    throw new SpillCorruptException("Segment " + segment + " ends inside a record");
                }
            }
        }

        @Override
        public void close() {
            closeQuietly(channel);
            channel = null;
        }
    }
}
