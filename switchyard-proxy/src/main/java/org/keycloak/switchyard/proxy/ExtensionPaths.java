// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.util.List;

/**
 * Recognizes the paths of the Switchyard extension's endpoints in every form Keycloak resolves to them (R-PRX-39, R-PRX-40, D-85).
 * A path matches when any of its {@link KeycloakPath#forms forms} does.
 */
final class ExtensionPaths {

    private static final String SEGMENT = "switchyard";

    private ExtensionPaths() {
    }

    /** Returns whether the raw path (without a query) is one of the extension's, or throws if it does not decode. */
    static boolean matches(String rawPath) throws KeycloakPath.MalformedPathException {
        boolean matches = false;
        for (List<String> segments : KeycloakPath.forms(rawPath)) {
            matches |= matches(segments);
        }
        return matches;
    }

    private static boolean matches(List<String> segments) {
        return segments.size() >= 3 && segments.get(0).equals("realms") && segments.get(2).equals(SEGMENT)
                || segments.size() >= 4 && segments.get(0).equals("admin") && segments.get(1).equals("realms")
                        && segments.get(3).equals(SEGMENT);
    }
}
