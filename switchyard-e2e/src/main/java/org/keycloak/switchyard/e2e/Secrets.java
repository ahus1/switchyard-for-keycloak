// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import java.security.SecureRandom;
import java.util.Base64;

/**
 * Secrets generated for one environment; nothing is stored in the repository.
 */
public record Secrets(String adminPassword, String userPassword, String clientSecret, String switchyardSecret, String databasePassword,
        String ldapAdminPassword) {

    private static final SecureRandom RANDOM = new SecureRandom();

    public static Secrets generate() {
        return new Secrets(random(), random(), random(), random(), random(), random());
    }

    private static String random() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
