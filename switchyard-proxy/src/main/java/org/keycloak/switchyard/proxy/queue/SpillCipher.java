// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * The key of a spill and the record format it seals (R-PRX-68, R-PRX-76, D-225).
 * The AES-256 key is generated when the spill starts and lives only in memory; one instance is shared by both targets' writers and the key files.
 * A record is a 36-byte header, a 12-byte nonce, the ciphertext and the 16-byte tag.
 * The header holds the {@code seqId}, the batch's size, its time of acceptance as seconds and nanoseconds, and the length of the rest, as big-endian
 * numbers; it is plain text, so the reader peeks at it without decrypting (D-280), and it is the associated data, so a changed header fails the
 * authentication.
 * The nonce is 4 random bytes chosen at start and a counter shared by every writer, so none repeats under the key.
 * A {@link Cipher} is not thread-safe: each writer and reader obtains its own with {@link #newCipher()}.
 */
public final class SpillCipher {

    public static final int HEADER_BYTES = 36;
    public static final int NONCE_BYTES = 12;
    static final int TAG_BYTES = 16;
    /** The bytes a record adds to its payload. */
    static final int OVERHEAD = HEADER_BYTES + NONCE_BYTES + TAG_BYTES;

    private final SecretKey key;
    private final int noncePrefix;
    private final AtomicLong counter = new AtomicLong();

    public SpillCipher() {
        SecureRandom random = new SecureRandom();
        try {
            KeyGenerator generator = KeyGenerator.getInstance("AES");
            generator.init(256, random);
            key = generator.generateKey();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-256 is not available", e);
        }
        noncePrefix = random.nextInt();
    }

    Cipher newCipher() {
        try {
            return Cipher.getInstance("AES/GCM/NoPadding");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES/GCM is not available", e);
        }
    }

    /** Builds the whole record, ready to write. */
    ByteBuffer seal(Cipher cipher, long seqId, long size, Instant acceptedAt, byte[] payload) {
        byte[] record = new byte[OVERHEAD + payload.length];
        ByteBuffer buffer = ByteBuffer.wrap(record);
        buffer.putLong(seqId).putLong(size).putLong(acceptedAt.getEpochSecond()).putInt(acceptedAt.getNano())
                .putLong(NONCE_BYTES + payload.length + TAG_BYTES);
        buffer.putInt(noncePrefix).putLong(counter.getAndIncrement());
        try {
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BYTES * 8, record, HEADER_BYTES, NONCE_BYTES));
            cipher.updateAAD(record, 0, HEADER_BYTES);
            cipher.doFinal(payload, 0, payload.length, record, HEADER_BYTES + NONCE_BYTES);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("A spill record could not be sealed", e);
        }
        buffer.position(0);
        return buffer;
    }

    /** Decrypts the rest of a record (nonce, ciphertext, tag) read after its header, which is the associated data. */
    byte[] open(Cipher cipher, long seqId, byte[] header, byte[] rest) throws SpillCorruptException {
        try {
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BYTES * 8, rest, 0, NONCE_BYTES));
            cipher.updateAAD(header);
            return cipher.doFinal(rest, NONCE_BYTES, rest.length - NONCE_BYTES);
        } catch (AEADBadTagException e) {
            throw new SpillCorruptException("The record " + seqId + " failed its authentication", e);
        } catch (GeneralSecurityException e) {
            throw new SpillCorruptException("The record " + seqId + " could not be decrypted", e);
        }
    }
}
