// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.singleuse;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Translates the single-use keys of used client assertions and JWT authorization grants between the key formats (R-APL-29, L-29).
 * Keycloak 26.6 stores the bare token ID; 26.7 and later prefix it with the validator's class name in lower case.
 * Neither the value nor the notes tell a bare token ID from the other records without notes, so a record without notes from a source
 * before 26.7 is also stored under each prefix; an extra key blocks only a token ID equal to another record's key until it expires.
 */
public final class AssertionKeys {

    static final List<String> PREFIXES = List.of("jwtclientvalidator:", "jwtclientsecretvalidator:", "federatedjwtclientvalidator:",
            "defaultjwtauthorizationgrantvalidator:", "idjwtauthorizationgrantvalidator:");

    private static final Pattern VERSION = Pattern.compile("^(\\d+)\\.(\\d+)(?:[.\\-+].*)?$");

    private static final boolean PREFIXED = prefixed();

    private AssertionKeys() {
    }

    /** The keys under which this Keycloak stores a record that a source of {@code sourceVersion} sent under {@code key}, the key itself first. */
    public static List<String> keys(String key, Map<String, String> notes, String sourceVersion) {
        return keys(key, notes, sourceVersion, PREFIXED);
    }

    static List<String> keys(String key, Map<String, String> notes, String sourceVersion, boolean prefixed) {
        var keys = new ArrayList<String>();
        keys.add(key);
        if (prefixed) {
            if ((notes == null || notes.isEmpty()) && Boolean.FALSE.equals(prefixedIn(sourceVersion))) {
                PREFIXES.forEach(prefix -> keys.add(prefix + key));
            }
        } else {
            PREFIXES.stream().filter(key::startsWith).findFirst().ifPresent(prefix -> keys.add(key.substring(prefix.length())));
        }
        return keys;
    }

    /** Whether a Keycloak version prefixes the keys, or null for a version it cannot read. */
    static Boolean prefixedIn(String version) {
        Matcher match = version == null ? null : VERSION.matcher(version.trim());
        if (match == null || !match.matches()) {
            return null;
        }
        int major = Integer.parseInt(match.group(1));
        int minor = Integer.parseInt(match.group(2));
        return major > 26 || major == 26 && minor >= 7;
    }

    // Detecting the class that 26.7 adds rather than comparing versions also covers a backport.
    private static boolean prefixed() {
        try {
            Class.forName("org.keycloak.protocol.oidc.grants.DefaultJWTAuthorizationGrantValidator", false, AssertionKeys.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }
}
