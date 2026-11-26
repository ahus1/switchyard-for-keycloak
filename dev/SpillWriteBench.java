// SPDX-License-Identifier: Apache-2.0

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Times the append of spill records as 018's plan describes them (investigation 2): one {@code FileChannel.write} per record, without {@code force},
 * with and without a reader that follows the writer.
 * Usage: {@code java dev/SpillWriteBench.java [directory] [records]}; the directory defaults to {@code dev/.generated/bench}.
 */
public final class SpillWriteBench {

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args.length > 0 ? args[0] : "dev/.generated/bench");
        int records = args.length > 1 ? Integer.parseInt(args[1]) : 30_000;
        Files.createDirectories(dir);
        KeyGenerator generator = KeyGenerator.getInstance("AES");
        generator.init(256);
        SecretKey key = generator.generateKey();
        System.out.printf("%-8s %-7s %10s %10s %10s %10s%n", "size", "reader", "mean µs", "p99 µs", "max µs", "MB/s");
        for (int size : new int[] {2048, 4096, 16384}) {
            for (boolean reader : new boolean[] {false, true}) {
                run(dir.resolve("bench-" + size + "-" + reader + ".seg"), key, size, records, reader);
            }
        }
    }

    private static void run(Path file, SecretKey key, int size, int records, boolean withReader) throws Exception {
        Files.deleteIfExists(file);
        byte[] json = new byte[size];
        new SecureRandom().nextBytes(json);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        byte[] nonce = new byte[12];
        long[] nanos = new long[records];
        AtomicLong published = new AtomicLong();
        AtomicBoolean done = new AtomicBoolean();
        Thread reader = withReader ? Thread.ofPlatform().start(() -> follow(file, published, done)) : null;
        long start = System.nanoTime();
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            long position = 0;
            for (int i = 0; i < records; i++) {
                ByteBuffer.wrap(nonce).putLong(4, i);
                cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce));
                cipher.updateAAD(ByteBuffer.allocate(8).putLong(0, i).array());
                byte[] sealed = cipher.doFinal(json);
                ByteBuffer record = ByteBuffer.allocate(16 + 12 + sealed.length);
                record.putLong(i).putLong(12 + sealed.length).put(nonce).put(sealed).flip();
                long before = System.nanoTime();
                while (record.hasRemaining()) {
                    position += channel.write(record);
                }
                nanos[i] = System.nanoTime() - before;
                published.set(position);
            }
        }
        double seconds = (System.nanoTime() - start) / 1e9;
        done.set(true);
        if (reader != null) {
            reader.join();
        }
        long bytes = Files.size(file);
        Files.delete(file);
        Arrays.sort(nanos);
        double mean = Arrays.stream(nanos).average().orElse(0) / 1000;
        System.out.printf("%-8d %-7s %10.1f %10.1f %10.1f %10.0f%n", size, withReader, mean, nanos[(int) (records * 0.99)] / 1000.0,
                nanos[records - 1] / 1000.0, bytes / 1e6 / seconds);
    }

    private static void follow(Path file, AtomicLong published, AtomicBoolean done) {
        ByteBuffer buffer = ByteBuffer.allocateDirect(1 << 20);
        try {
            while (!Files.exists(file)) {
                Thread.onSpinWait();
            }
            try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
                long position = 0;
                while (!done.get() || position < published.get()) {
                    long end = published.get();
                    if (position >= end) {
                        Thread.sleep(1);
                        continue;
                    }
                    buffer.clear().limit((int) Math.min(buffer.capacity(), end - position));
                    position += channel.read(buffer, position);
                }
            }
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
