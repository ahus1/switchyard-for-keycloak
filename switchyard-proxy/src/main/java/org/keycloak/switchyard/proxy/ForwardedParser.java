// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the client from the {@code Forwarded} (RFC 7239) or {@code X-Forwarded-*} headers sent by a trusted proxy (R-PRX-17, R-PRX-18).
 * Every result is empty when the headers are missing or malformed, so the caller falls back to the peer.
 * A {@code for} value that is not an IP literal, such as {@code unknown} or an obfuscated identifier, counts as malformed.
 */
final class ForwardedParser {

    /** The client; {@code proto} and {@code host} are {@code null} when the headers do not name them. */
    record Client(String address, String proto, String host) {
    }

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9!#$%&'*+.^_`|~-]+");
    private static final Pattern V4_NODE = Pattern.compile("([0-9.]+)(?::\\d{1,5})?");
    private static final Pattern V6_NODE = Pattern.compile("\\[([0-9A-Fa-f:.]+)](?::\\d{1,5})?");
    private static final Pattern HOST = Pattern.compile("(?:[A-Za-z0-9.-]+|\\[[0-9A-Fa-f:.]+])(?::\\d{1,5})?");

    private ForwardedParser() {
    }

    static Optional<Client> forwarded(List<String> headers, TrustedProxies trusted) {
        List<Map<String, String>> elements = elements(String.join(",", headers));
        if (elements == null || elements.isEmpty()) {
            return Optional.empty();
        }
        List<String> addresses = new ArrayList<>();
        for (Map<String, String> element : elements) {
            String address = node(element.get("for"), false);
            if (address == null) {
                return Optional.empty();
            }
            addresses.add(address);
        }
        Map<String, String> chosen = elements.get(pick(addresses, trusted));
        String proto = chosen.get("proto");
        String host = chosen.get("host");
        if (proto != null && (proto = proto(proto)) == null || host != null && !HOST.matcher(host).matches()) {
            return Optional.empty();
        }
        return Optional.of(new Client(node(chosen.get("for"), false), proto, host));
    }

    static Optional<Client> xForwarded(List<String> forHeaders, List<String> protoHeaders, List<String> hostHeaders,
            TrustedProxies trusted) {
        if (forHeaders.isEmpty()) {
            return Optional.empty();
        }
        List<String> addresses = new ArrayList<>();
        for (String value : values(forHeaders)) {
            String address = node(value, true);
            if (address == null) {
                return Optional.empty();
            }
            addresses.add(address);
        }
        String proto = last(protoHeaders);
        String host = last(hostHeaders);
        if (proto != null && (proto = proto(proto)) == null || host != null && !HOST.matcher(host).matches()) {
            return Optional.empty();
        }
        return Optional.of(new Client(addresses.get(pick(addresses, trusted)), proto, host));
    }

    /** Walks from right to left to the first address that is not a trusted proxy; the leftmost one if all are trusted. */
    private static int pick(List<String> addresses, TrustedProxies trusted) {
        for (int i = addresses.size() - 1; i > 0; i--) {
            if (!trusted.contains(addresses.get(i))) {
                return i;
            }
        }
        return 0;
    }

    private static String proto(String value) {
        String lower = value.toLowerCase(Locale.ROOT);
        return lower.equals("http") || lower.equals("https") ? lower : null;
    }

    /** Returns the IP literal of a node, without brackets and port, or {@code null}; bare IPv6 is accepted only in {@code X-Forwarded-For}. */
    private static String node(String value, boolean bareIpv6) {
        if (value == null) {
            return null;
        }
        Matcher v6 = V6_NODE.matcher(value);
        if (v6.matches()) {
            return TrustedProxies.literal(v6.group(1)) != null ? v6.group(1) : null;
        }
        Matcher v4 = V4_NODE.matcher(value);
        if (v4.matches() && TrustedProxies.literal(v4.group(1)) != null && TrustedProxies.literal(v4.group(1)).length == 4) {
            return v4.group(1);
        }
        return bareIpv6 && value.indexOf(':') >= 0 && TrustedProxies.literal(value) != null ? value : null;
    }

    private static List<String> values(List<String> headers) {
        List<String> values = new ArrayList<>();
        for (String header : headers) {
            for (String value : header.split(",", -1)) {
                values.add(value.trim());
            }
        }
        return values;
    }

    private static String last(List<String> headers) {
        if (headers.isEmpty()) {
            return null;
        }
        List<String> values = values(headers);
        return values.get(values.size() - 1);
    }

    /** Splits a {@code Forwarded} value into elements of lower-cased parameter names and unquoted values; {@code null} if malformed. */
    private static List<Map<String, String>> elements(String header) {
        List<Map<String, String>> elements = new ArrayList<>();
        Map<String, String> element = new HashMap<>();
        int i = 0;
        int n = header.length();
        while (true) {
            i = skipSpace(header, i);
            int start = i;
            while (i < n && header.charAt(i) != '=' && header.charAt(i) != ';' && header.charAt(i) != ',') {
                i++;
            }
            String name = header.substring(start, i).trim().toLowerCase(Locale.ROOT);
            if (!TOKEN.matcher(name).matches() || i == n || header.charAt(i) != '=') {
                return null;
            }
            i++;
            String value;
            if (i < n && header.charAt(i) == '"') {
                var quoted = new StringBuilder();
                i++;
                while (i < n && header.charAt(i) != '"') {
                    if (header.charAt(i) == '\\') {
                        i++;
                        if (i == n) {
                            return null;
                        }
                    }
                    quoted.append(header.charAt(i++));
                }
                if (i == n) {
                    return null;
                }
                i++;
                value = quoted.toString();
            } else {
                start = i;
                while (i < n && header.charAt(i) != ';' && header.charAt(i) != ',' && header.charAt(i) != ' ' && header.charAt(i) != '\t') {
                    i++;
                }
                value = header.substring(start, i);
                if (!TOKEN.matcher(value).matches()) {
                    return null;
                }
            }
            if (element.put(name, value) != null) {
                return null;
            }
            i = skipSpace(header, i);
            if (i == n) {
                elements.add(element);
                return elements;
            }
            if (header.charAt(i) == ',') {
                elements.add(element);
                element = new HashMap<>();
            } else if (header.charAt(i) != ';') {
                return null;
            }
            i++;
        }
    }

    private static int skipSpace(String value, int i) {
        while (i < value.length() && (value.charAt(i) == ' ' || value.charAt(i) == '\t')) {
            i++;
        }
        return i;
    }
}
