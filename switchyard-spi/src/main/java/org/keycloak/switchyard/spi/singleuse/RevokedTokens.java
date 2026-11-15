// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.singleuse;

import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RevokedTokenProvider;
import org.keycloak.models.SingleUseObjectProvider;
import org.keycloak.switchyard.common.SingleUseKeys;

/**
 * Stores and looks up revoked tokens through {@code RevokedTokenProvider} where Keycloak has it (from 26.7), and otherwise as the
 * single-use record {@code <id>.revoked} (R-APL-17, R-RSY-5, D-42).
 */
public final class RevokedTokens {

    private static final boolean PROVIDER = provider();

    private RevokedTokens() {
    }

    /** Adds the token to the revoked tokens for the lifespan; an existing entry is no error. */
    public static void put(KeycloakSession session, String id, long lifespanSeconds) {
        if (PROVIDER) {
            Provider.put(session, id, lifespanSeconds);
        } else {
            session.getProvider(SingleUseObjectProvider.class).putIfAbsent(id + SingleUseKeys.REVOKED_SUFFIX, lifespanSeconds);
        }
    }

    public static boolean contains(KeycloakSession session, String id) {
        return PROVIDER ? Provider.contains(session, id)
                : session.getProvider(SingleUseObjectProvider.class).contains(id + SingleUseKeys.REVOKED_SUFFIX);
    }

    private static boolean provider() {
        try {
            Class.forName("org.keycloak.models.RevokedTokenProvider", false, RevokedTokens.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    // Loaded only where the interface exists, as the SPI compiles against a stub that the JAR leaves out (D-41).
    private static final class Provider {

        static void put(KeycloakSession session, String id, long lifespanSeconds) {
            session.getProvider(RevokedTokenProvider.class).put(id, lifespanSeconds);
        }

        static boolean contains(KeycloakSession session, String id) {
            return session.getProvider(RevokedTokenProvider.class).contains(id);
        }
    }
}
