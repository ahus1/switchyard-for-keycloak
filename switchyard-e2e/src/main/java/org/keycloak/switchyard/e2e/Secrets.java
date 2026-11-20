// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import java.security.SecureRandom;
import java.util.Base64;

/**
 * Secrets generated for one environment; nothing is stored in the repository.
 * The encryption key is the base64-encoded 256-bit key that both clusters share (R-CFG-3).
 */
public record Secrets(String adminPassword, String userPassword, String clientSecret, String switchyardSecret, String databasePassword,
        String ldapAdminPassword, String encryptionKey) {

    private static final SecureRandom RANDOM = new SecureRandom();

    public static Secrets generate() {
        byte[] key = new byte[32];
        RANDOM.nextBytes(key);
        return new Secrets(random(), random(), random(), random(), random(), random(), Base64.getEncoder().encodeToString(key));
    }

    private static String random() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
