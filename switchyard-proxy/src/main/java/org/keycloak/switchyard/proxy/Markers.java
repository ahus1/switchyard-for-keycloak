// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import org.keycloak.switchyard.common.ClusterName;

/** Adds, reads and strips the cluster markers of D-9 (R-PRX-3 … R-PRX-6). All methods are pure string functions. */
final class Markers {

    static final String SESSION_COOKIE = "AUTH_SESSION_ID";

    private Markers() {
    }

    /** A rewritten value and the cluster its marker named, or {@code null} when it carried none. */
    record Stripped(String value, ClusterName marker) {
    }

    private static String suffix(ClusterName cluster) {
        return "~sy-" + cluster.name().toLowerCase();
    }

    private static String prefix(ClusterName cluster) {
        return "sy-" + cluster.name().toLowerCase() + "~";
    }

    /** Strips the markers of every {@code AUTH_SESSION_ID} cookie in a {@code Cookie} header; other cookies stay byte for byte. */
    static Stripped stripCookieHeader(String header) {
        ClusterName marker = null;
        var rebuilt = new StringBuilder();
        String[] parts = header.split(";", -1);
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            int equals = part.indexOf('=');
            if (equals >= 0 && part.substring(0, equals).trim().equals(SESSION_COOKIE)) {
                String raw = part.substring(equals + 1);
                String trimmed = raw.trim();
                boolean quoted = trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"");
                String value = quoted ? trimmed.substring(1, trimmed.length() - 1) : trimmed;
                for (ClusterName cluster : ClusterName.values()) {
                    if (value.endsWith(suffix(cluster))) {
                        marker = marker == null ? cluster : marker;
                        String bare = value.substring(0, value.length() - suffix(cluster).length());
                        part = part.substring(0, equals + 1) + raw.substring(0, raw.indexOf(trimmed))
                                + (quoted ? '"' + bare + '"' : bare)
                                + raw.substring(raw.indexOf(trimmed) + trimmed.length());
                        break;
                    }
                }
            }
            rebuilt.append(i > 0 ? ";" : "").append(part);
        }
        return new Stripped(rebuilt.toString(), marker);
    }

    /** Appends the marker to the value of an {@code AUTH_SESSION_ID} {@code Set-Cookie}; any other cookie and an empty value stay unchanged. */
    static String markSetCookie(String setCookie, ClusterName upstream) {
        int equals = setCookie.indexOf('=');
        if (equals < 0 || !setCookie.substring(0, equals).trim().equals(SESSION_COOKIE)) {
            return setCookie;
        }
        int end = setCookie.indexOf(';', equals);
        if (end < 0) {
            end = setCookie.length();
        }
        String value = setCookie.substring(equals + 1, end).stripTrailing();
        int valueEnd = equals + 1 + value.length();
        boolean quoted = value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"");
        if (value.isEmpty() || quoted && value.length() == 2) {
            return setCookie;
        }
        int insertAt = quoted ? valueEnd - 1 : valueEnd;
        return setCookie.substring(0, insertAt) + suffix(upstream) + setCookie.substring(insertAt);
    }

    /** Prefixes the authorization code of a redirect {@code Location} unless it is a hybrid or JARM response (R-PRX-5). */
    static String markLocation(String location, ClusterName upstream) {
        int hash = location.indexOf('#');
        String beforeFragment = hash < 0 ? location : location.substring(0, hash);
        String fragment = hash < 0 ? null : location.substring(hash + 1);
        int question = beforeFragment.indexOf('?');
        String base = question < 0 ? beforeFragment : beforeFragment.substring(0, question);
        String query = question < 0 ? null : beforeFragment.substring(question + 1);
        if (hasParameter(query, "id_token") || hasParameter(fragment, "id_token")
                || hasParameter(query, "response") || hasParameter(fragment, "response")) {
            return location;
        }
        String markedQuery = markCode(query, upstream);
        String markedFragment = markCode(fragment, upstream);
        if (markedQuery == query && markedFragment == fragment) {
            return location;
        }
        var result = new StringBuilder(base);
        if (markedQuery != null) {
            result.append('?').append(markedQuery);
        }
        if (markedFragment != null) {
            result.append('#').append(markedFragment);
        }
        return result.toString();
    }

    private static boolean hasParameter(String parameters, String name) {
        if (parameters == null) {
            return false;
        }
        for (String pair : parameters.split("&")) {
            if (decode(nameOf(pair)).equals(name)) {
                return true;
            }
        }
        return false;
    }

    /** Returns the same instance when there is no non-empty {@code code} parameter. */
    private static String markCode(String parameters, ClusterName upstream) {
        if (parameters == null) {
            return null;
        }
        String[] pairs = parameters.split("&", -1);
        for (int i = 0; i < pairs.length; i++) {
            int equals = pairs[i].indexOf('=');
            if (equals > 0 && equals < pairs[i].length() - 1 && decode(pairs[i].substring(0, equals)).equals("code")) {
                pairs[i] = pairs[i].substring(0, equals + 1) + prefix(upstream) + pairs[i].substring(equals + 1);
                return String.join("&", pairs);
            }
        }
        return parameters;
    }

    /**
     * Strips a code marker from a form body and reads its {@code grant_type}.
     * Returns the new body and the marker, or {@code null} when the request is not an authorization code grant.
     */
    static Stripped stripTokenBody(String body) {
        String[] pairs = body.split("&", -1);
        boolean authorizationCode = false;
        for (String pair : pairs) {
            if (decode(nameOf(pair)).equals("grant_type") && decode(valueOf(pair)).equals("authorization_code")) {
                authorizationCode = true;
            }
        }
        if (!authorizationCode) {
            return null;
        }
        for (int i = 0; i < pairs.length; i++) {
            if (!decode(nameOf(pairs[i])).equals("code")) {
                continue;
            }
            String code = decode(valueOf(pairs[i]));
            for (ClusterName cluster : ClusterName.values()) {
                if (code.startsWith(prefix(cluster))) {
                    String rest = code.substring(prefix(cluster).length());
                    pairs[i] = nameOf(pairs[i]) + "=" + URLEncoder.encode(rest, StandardCharsets.UTF_8);
                    return new Stripped(String.join("&", pairs), cluster);
                }
            }
            return new Stripped(body, null);
        }
        return new Stripped(body, null);
    }

    private static String nameOf(String pair) {
        int equals = pair.indexOf('=');
        return equals < 0 ? pair : pair.substring(0, equals);
    }

    private static String valueOf(String pair) {
        int equals = pair.indexOf('=');
        return equals < 0 ? "" : pair.substring(equals + 1);
    }

    private static String decode(String component) {
        try {
            return URLDecoder.decode(component, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return component;
        }
    }
}
