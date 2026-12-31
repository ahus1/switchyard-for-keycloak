// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import java.security.SecureRandom;
import java.util.Base64;

/**
 * Secrets generated for one environment; nothing is stored in the repository.
 * The encryption key is the base64-encoded 256-bit key that both clusters share (R-CFG-3).
 * The admin client secret is the bootstrap admin client's, which the tests and the sandbox use for the admin REST API.
 */
public record Secrets(String adminPassword, String userPassword, String clientSecret, String switchyardSecret, String databasePassword,
        String ldapAdminPassword, String encryptionKey, String adminClientSecret) {

    /** The admin's password in a sandbox on the loopback interface, which a presenter types in the browser (R-SBX-17, D-163). */
    public static final String SANDBOX_ADMIN_PASSWORD = "admin";

    /** The password of every user in the realms and in the directory in a sandbox on the loopback interface (R-SBX-17, D-163). */
    public static final String SANDBOX_USER_PASSWORD = "password";

    /** The database password in a sandbox on the loopback interface, which a developer types in a database tool (R-SBX-33). */
    public static final String SANDBOX_DATABASE_PASSWORD = "keycloak";

    private static final SecureRandom RANDOM = new SecureRandom();

    public static Secrets generate() {
        byte[] key = new byte[32];
        RANDOM.nextBytes(key);
        return new Secrets(random(), random(), random(), random(), random(), random(), Base64.getEncoder().encodeToString(key), random());
    }

    /**
     * The secrets of a sandbox: on the loopback interface, the passwords a person types in the browser or a database tool are fixed, and everything that only
     * scripts and containers read stays generated; on another address, every password is generated (R-SBX-17).
     */
    public static Secrets sandbox(boolean loopback) {
        Secrets generated = generate();
        return loopback
                ? new Secrets(SANDBOX_ADMIN_PASSWORD, SANDBOX_USER_PASSWORD, generated.clientSecret(), generated.switchyardSecret(),
                        SANDBOX_DATABASE_PASSWORD, generated.ldapAdminPassword(), generated.encryptionKey(), generated.adminClientSecret())
                : generated;
    }

    private static String random() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
