// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Encrypts and decrypts the body of an item with AES-256-GCM, a 96-bit random nonce and a 128-bit tag (R-SPI-66).
 * The key never leaves the node; batches name it by its key ID (R-SPI-67, D-108).
 */
public final class ItemCipher {

    public static final int KEY_BYTES = 32;
    static final int NONCE_BYTES = 12;
    static final int TAG_BITS = 128;
    private static final String KEY_ID_LABEL = "switchyard-key-id";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SecretKey key;
    private final String keyId;

    public ItemCipher(SecretKey key) {
        if (key.getEncoded() == null || key.getEncoded().length != KEY_BYTES) {
            throw new IllegalArgumentException("the encryption key must have " + KEY_BYTES + " bytes");
        }
        this.key = key;
        this.keyId = keyId(key);
    }

    /** The encrypted body of an item and the nonce it was encrypted with. */
    public record Sealed(byte[] nonce, byte[] body) {
    }

    /** An item that does not decrypt with this key and its authenticated data: another key, or a changed body, nonce or authenticated data. */
    public static final class AuthenticationException extends Exception {
        AuthenticationException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Parses a base64-encoded key of {@value #KEY_BYTES} bytes.
     *
     * @throws IllegalArgumentException with a message that never contains the value
     */
    public static SecretKey parseKey(String base64) {
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(base64.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("not base64");
        }
        if (bytes.length != KEY_BYTES) {
            throw new IllegalArgumentException("not a " + KEY_BYTES * 8 + "-bit key, but " + bytes.length * 8 + " bits");
        }
        return new SecretKeySpec(bytes, "AES");
    }

    /** The first 8 bytes of HMAC-SHA256 over a label with the key, as 16 lowercase hex characters (D-108). */
    public static String keyId(SecretKey key) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getEncoded(), "HmacSHA256"));
            byte[] digest = mac.doFinal(KEY_ID_LABEL.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 is not available", e);
        }
    }

    public String keyId() {
        return keyId;
    }

    public Sealed encrypt(byte[] plaintext, byte[] associatedData) {
        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(associatedData);
            return new Sealed(nonce, cipher.doFinal(plaintext));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM is not available", e);
        }
    }

    public byte[] decrypt(Sealed sealed, byte[] associatedData) throws AuthenticationException {
        if (sealed.nonce() == null || sealed.nonce().length != NONCE_BYTES || sealed.body() == null) {
            throw new AuthenticationException("the item has no " + NONCE_BYTES + "-byte nonce or no body", null);
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, sealed.nonce()));
            cipher.updateAAD(associatedData);
            return cipher.doFinal(sealed.body());
        } catch (AEADBadTagException e) {
            throw new AuthenticationException("the item does not authenticate with key " + keyId, e);
        } catch (GeneralSecurityException e) {
            throw new AuthenticationException("the item does not decrypt with key " + keyId + ": " + e.getClass().getSimpleName(), e);
        }
    }

    @Override
    public String toString() {
        return "ItemCipher[keyId=" + keyId + "]";
    }
}
