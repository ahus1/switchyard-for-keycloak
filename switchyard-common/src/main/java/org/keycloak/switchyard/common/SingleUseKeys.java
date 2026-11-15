// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/** The hash that orders and names single-use records without carrying their keys (R-WIRE-1, R-CFG-4). */
public final class SingleUseKeys {

    /** The suffix of the single-use key under which Keycloak keeps a revoked token. */
    public static final String REVOKED_SUFFIX = ".revoked";

    private SingleUseKeys() {
    }

    /** SHA-256 of the UTF-8 key, in base64url without padding. */
    public static String hash(String key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The ordering hash of a revoked token: that of the key {@code <tokenId>.revoked}, whichever wrapper captured it. */
    public static String revokedTokenHash(String tokenId) {
        return hash(tokenId + REVOKED_SUFFIX);
    }
}
