// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * The counts that a proxy owns and reports to the controller in its poll (feature 027, R-STA-18, R-PRX-21, R-PRX-22, R-PRE-12): the requests held per target, the writes refused per code
 * since the proxy last woke, and the unknown writes per key since the proxy started.
 * The proxy keeps counting as before and only samples them; the controller shows each proxy's latest sample and never adds samples of different wake periods together.
 * Every limit below bounds a body that the controller must read, so {@link #MAX_BYTES} covers the worst case of JSON escaping and the poll's body limit includes it.
 *
 * @param targets      the hold counts per cluster name
 * @param refused      the refused writes per status code name since {@code refusedSince}
 * @param refusedSince when the proxy last woke, or {@code null} while it has not since it started
 * @param unknown      the unknown writes per key; the keys beyond the proxy's bound are counted under {@code other}
 */
public record ProxyCounters(Map<String, Target> targets, Map<String, Long> refused, Instant refusedSince, Map<String, Long> unknown) {

    /** The hold counts of one target since the proxy started. */
    public record Target(long held, long holdTimeouts, long holdOverflows) {
    }

    /** The proxy's bound of 1000 unknown keys, and the key {@code other} for the rest. */
    public static final int MAX_UNKNOWN_KEYS = 1_000 + 1;
    /** The longest unknown-write key, in characters (R-PRX-57). */
    public static final int MAX_KEY_CHARS = 200;
    public static final int MAX_REFUSED_CODES = 64;
    public static final int MAX_CODE_CHARS = 64;
    public static final int MAX_TARGETS = 8;
    public static final String OTHER = "other";

    /** Every character of a key may be escaped as {@code \}{@code uXXXX}; a string adds its quotes, a colon and a comma, and a count has at most 19 digits. */
    private static final int WORST_CASE_ENTRY = 6 * MAX_KEY_CHARS + 2 + 1 + 19 + 1;
    private static final int WORST_CASE_CODE_ENTRY = 6 * MAX_CODE_CHARS + 2 + 1 + 19 + 1;
    /** The refused codes, the targets with their three names, the time and the member names, rounded up. */
    private static final int REST = MAX_REFUSED_CODES * WORST_CASE_CODE_ENTRY + MAX_TARGETS * (6 * MAX_CODE_CHARS + 200) + 1024;

    /** The most bytes of UTF-8 that the {@code counters} member of a poll takes. */
    public static final int MAX_BYTES = MAX_UNKNOWN_KEYS * WORST_CASE_ENTRY + REST;

    public ProxyCounters {
        targets = Map.copyOf(targets);
        refused = Map.copyOf(refused);
        unknown = Map.copyOf(unknown);
    }

    /**
     * Counts as the proxy samples them, normalized to the protocol's limits: a key beyond {@link #MAX_KEY_CHARS} is cut, and keys beyond {@link #MAX_UNKNOWN_KEYS} are counted under
     * {@code other}, so no count is lost.
     */
    public static ProxyCounters of(Map<String, Target> targets, Map<String, Long> refused, Instant refusedSince, Map<String, Long> unknown) {
        Map<String, Long> bounded = new LinkedHashMap<>();
        for (Map.Entry<String, Long> e : unknown.entrySet()) {
            String key = cut(e.getKey());
            int real = bounded.size() - (bounded.containsKey(OTHER) ? 1 : 0);
            if (!key.equals(OTHER) && !bounded.containsKey(key) && real >= MAX_UNKNOWN_KEYS - 1) {
                key = OTHER;
            }
            bounded.merge(key, e.getValue(), Long::sum);
        }
        return new ProxyCounters(targets, refused, refusedSince, bounded);
    }

    private static String cut(String key) {
        if (key.length() <= MAX_KEY_CHARS) {
            return key;
        }
        int end = Character.isHighSurrogate(key.charAt(MAX_KEY_CHARS - 1)) ? MAX_KEY_CHARS - 1 : MAX_KEY_CHARS;
        return key.substring(0, end);
    }

    public ObjectNode toJson(ObjectMapper mapper) {
        ObjectNode node = mapper.createObjectNode();
        ObjectNode held = node.putObject("targets");
        targets.forEach((name, t) -> held.putObject(name).put("held", t.held()).put("holdTimeouts", t.holdTimeouts()).put("holdOverflows", t.holdOverflows()));
        ObjectNode refusedNode = node.putObject("refused");
        refused.forEach(refusedNode::put);
        if (refusedSince == null) {
            node.putNull("refusedSince");
        } else {
            node.put("refusedSince", refusedSince.toString());
        }
        ObjectNode unknownNode = node.putObject("unknown");
        unknown.forEach(unknownNode::put);
        return node;
    }

    /**
     * Reads the {@code counters} member of a poll, or returns {@code null} when it is missing or null.
     *
     * @throws IllegalArgumentException when the member does not keep to the limits
     */
    public static ProxyCounters fromJson(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException("counters");
        }
        Map<String, Target> targets = new LinkedHashMap<>();
        JsonNode held = object(node, "targets", MAX_TARGETS);
        for (Iterator<String> names = held.fieldNames(); names.hasNext();) {
            String name = names.next();
            JsonNode t = held.get(name);
            if (name.length() > MAX_CODE_CHARS || !t.isObject()) {
                throw new IllegalArgumentException("targets");
            }
            targets.put(name, new Target(number(t, "held"), number(t, "holdTimeouts"), number(t, "holdOverflows")));
        }
        Map<String, Long> refused = counts(object(node, "refused", MAX_REFUSED_CODES), MAX_CODE_CHARS);
        Map<String, Long> unknown = counts(object(node, "unknown", MAX_UNKNOWN_KEYS), MAX_KEY_CHARS);
        Instant since = null;
        JsonNode sinceNode = node.path("refusedSince");
        if (!sinceNode.isMissingNode() && !sinceNode.isNull()) {
            if (!sinceNode.isTextual()) {
                throw new IllegalArgumentException("refusedSince");
            }
            try {
                since = Instant.parse(sinceNode.asText());
            } catch (DateTimeParseException e) {
                throw new IllegalArgumentException("refusedSince", e);
            }
        }
        return new ProxyCounters(targets, refused, since, unknown);
    }

    private static JsonNode object(JsonNode parent, String field, int maxEntries) {
        JsonNode value = parent.path(field);
        if (!value.isObject() || value.size() > maxEntries) {
            throw new IllegalArgumentException(field);
        }
        return value;
    }

    private static Map<String, Long> counts(JsonNode object, int maxKeyChars) {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (Iterator<String> names = object.fieldNames(); names.hasNext();) {
            String name = names.next();
            if (name.length() > maxKeyChars) {
                throw new IllegalArgumentException("key");
            }
            counts.put(name, number(object, name));
        }
        return counts;
    }

    private static long number(JsonNode body, String field) {
        JsonNode value = body.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.asLong() < 0) {
            throw new IllegalArgumentException(field);
        }
        return value.asLong();
    }
}
