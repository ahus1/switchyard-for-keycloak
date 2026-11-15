// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.singleuse;

/**
 * Translates the single-use key of a pushed authorization request between the wire and this Keycloak (D-51).
 * The wire uses {@code par:<key>}, as 26.6.4 does; 26.8.2 stores {@code par:<realmId>:<key>}.
 */
public final class ParKeys {

    private static final String PREFIX = "par:";

    private static final boolean REALM_SCOPED = realmScoped();

    private ParKeys() {
    }

    /** The wire form of a key that this Keycloak wrote in the realm. */
    public static String toWire(String key, String realmId) {
        String scoped = PREFIX + realmId + ":";
        return key.startsWith(scoped) ? PREFIX + key.substring(scoped.length()) : key;
    }

    /** The key under which this Keycloak keeps a record of the realm that the wire names by {@code key}. */
    public static String fromWire(String key, String realmId) {
        return REALM_SCOPED && key.startsWith(PREFIX) ? PREFIX + realmId + ":" + key.substring(PREFIX.length()) : key;
    }

    // Detecting the method rather than comparing versions also covers a backport.
    private static boolean realmScoped() {
        try {
            Class.forName("org.keycloak.protocol.oidc.par.endpoints.ParEndpoint", false, ParKeys.class.getClassLoader())
                    .getMethod("buildCacheKey", String.class, String.class);
            return true;
        } catch (ClassNotFoundException | NoSuchMethodException | LinkageError e) {
            return false;
        }
    }
}
