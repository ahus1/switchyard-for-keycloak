// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.freeze;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeType;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLParser;
import org.keycloak.switchyard.common.LogValues;

/**
 * The compiled rules that classify a write: the operator's file and the built-in rules share this format, parser and validation (R-CFG-12, D-193).
 * Rules match the segments of one form of a path in order, {@code {name}} any one segment and a trailing {@code **} any rest, including none; the
 * first matching rule decides (D-195). Instances are immutable.
 */
public final class WriteRules implements org.keycloak.switchyard.proxy.state.ProxySnapshot.InstalledRules {

    /** The largest file the parser reads (D-194). */
    public static final int MAX_BYTES = 1024 * 1024;

    /** The methods of writes, in the order a rule's name lists them. */
    public static final List<String> WRITE_METHODS = List.of("POST", "PUT", "PATCH", "DELETE");

    public enum Category {
        OPEN,
        FROZEN
    }

    /** What a frozen rule answers instead of the default refusal; every field is optional, and {@code mediaType} and {@code body} come together. */
    public record Response(Integer status, String message, String mediaType, String body) {

        static final Response NONE = new Response(null, null, null, null);

        public boolean isEmpty() {
            return status == null && message == null && mediaType == null && body == null;
        }
    }

    /** A rule; {@code code} and {@code errorStyle} are set only by the built-in rules, otherwise {@code null}. */
    public record Rule(
            String name, List<String> methods, List<String> pattern, Category category, Response response, String code, String errorStyle) {

        /** Whether the rule applies to the method and the normalized segments of one form of a path. */
        public boolean matches(String method, List<String> segments) {
            if (!methods.contains(method)) {
                return false;
            }
            int last = pattern.size() - 1;
            boolean rest = last >= 0 && pattern.get(last).equals(REST);
            int fixed = rest ? last : pattern.size();
            if (rest ? segments.size() < fixed : segments.size() != fixed) {
                return false;
            }
            for (int i = 0; i < fixed; i++) {
                String part = pattern.get(i);
                if (!isParameter(part) && !part.equals(segments.get(i))) {
                    return false;
                }
            }
            return true;
        }
    }

    /** The file is invalid; the message names the rule and the error and quotes what the file contains. */
    public static final class InvalidRulesException extends IllegalArgumentException {

        InvalidRulesException(String message) {
            super(message);
        }

        InvalidRulesException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final String REST = "**";
    private static final int QUOTE_LIMIT = 200;
    private static final Pattern PARAMETER = Pattern.compile("\\{[A-Za-z][A-Za-z0-9_-]*}");
    private static final Set<String> TOP_LEVEL = Set.of("responses", "rules");
    private static final Set<String> RESPONSE_FIELDS = Set.of("status", "message", "mediaType", "body");
    private static final Set<String> RULE_FIELDS = Set.of("path", "methods", "category", "response", "status", "message", "mediaType", "body");
    private static final Set<String> BUILTIN_RULE_FIELDS = Set.of("code", "errorStyle");
    private static final Set<String> ERROR_STYLES = Set.of("oauth");

    private final List<Rule> rules;
    private final Map<String, Response> responses;
    private final String sha256;

    private WriteRules(List<Rule> rules, Map<String, Response> responses, String sha256) {
        this.rules = List.copyOf(rules);
        this.responses = Map.copyOf(responses);
        this.sha256 = sha256;
    }

    /** The rules in file order. */
    public List<Rule> rules() {
        return rules;
    }

    /** The named responses. */
    public Map<String, Response> responses() {
        return responses;
    }

    /** The SHA-256 of the file's bytes as lower-case hexadecimal. */
    public String sha256() {
        return sha256;
    }

    /** The first rule that matches the method and the segments of one form of a path, in file order. */
    public Optional<Rule> match(String method, List<String> segments) {
        for (Rule rule : rules) {
            if (rule.matches(method, segments)) {
                return Optional.of(rule);
            }
        }
        return Optional.empty();
    }

    /** Reads and parses the operator's file; {@code builtin} is false. */
    public static WriteRules read(Path file) {
        return parse(readContent(file), false);
    }

    /** Reads the bytes of the operator's file, refusing one above {@link #MAX_BYTES} before it is read. */
    public static byte[] readContent(Path file) {
        try {
            if (Files.size(file) > MAX_BYTES) {
                throw tooLarge();
            }
            return Files.readAllBytes(file);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the rules file " + file + ": " + e.getMessage(), e);
        }
    }

    /** The built-in rules, parsed once from the {@code builtin-rules.yaml} resource. */
    public static WriteRules builtin() {
        return Builtin.RULES;
    }

    private static final class Builtin {

        static final WriteRules RULES;

        static {
            InputStream in = WriteRules.class.getResourceAsStream("/builtin-rules.yaml");
            if (in == null) {
                throw new IllegalStateException("The resource builtin-rules.yaml is missing");
            }
            RULES = parseBuiltin(in);
        }
    }

    /** Parses a resource, such as the built-in rules, which may also set {@code code} and {@code errorStyle} on a rule. */
    public static WriteRules parseBuiltin(InputStream in) {
        try (in) {
            return parse(in.readNBytes(MAX_BYTES + 1), true);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Parses and validates a file.
     *
     * @param builtin whether a rule may also set {@code code} and {@code errorStyle}, which the operator's file does not accept
     * @throws InvalidRulesException when the file is not valid
     */
    public static WriteRules parse(byte[] content, boolean builtin) {
        if (content.length > MAX_BYTES) {
            throw tooLarge();
        }
        JsonNode root = readTree(content);
        if (root == null || !root.isObject()) {
            throw new InvalidRulesException("The rules file must be a mapping with the keys responses and rules");
        }
        checkFields(root, TOP_LEVEL, "The rules file");

        Map<String, Response> responses = new LinkedHashMap<>();
        JsonNode responsesNode = root.get("responses");
        if (responsesNode != null && !responsesNode.isNull()) {
            if (!responsesNode.isObject()) {
                throw new InvalidRulesException("responses must be a mapping of names to responses");
            }
            for (var entry : responsesNode.properties()) {
                String where = "response " + quote(entry.getKey());
                if (!entry.getValue().isObject()) {
                    throw new InvalidRulesException(where + ": must be a mapping");
                }
                checkFields(entry.getValue(), RESPONSE_FIELDS, where);
                responses.put(entry.getKey(), response(entry.getValue(), where));
            }
        }

        List<Rule> rules = new ArrayList<>();
        Set<String> names = new LinkedHashSet<>();
        JsonNode rulesNode = root.get("rules");
        if (rulesNode == null || rulesNode.isNull()) {
            throw new InvalidRulesException("The rules file has no rules key; it must be a list, which may be empty");
        }
        if (!rulesNode.isArray()) {
            throw new InvalidRulesException("rules must be a list");
        }
        int index = 0;
        for (JsonNode node : rulesNode) {
            index++;
            Rule rule = rule(node, index, responses, builtin);
            if (!names.add(rule.name())) {
                throw new InvalidRulesException("rule " + index + " (" + quote(rule.name()) + "): another rule has the same path and methods");
            }
            rules.add(rule);
        }
        return new WriteRules(rules, responses, sha256(content));
    }

    private static Rule rule(JsonNode node, int index, Map<String, Response> responses, boolean builtin) {
        String where = "rule " + index;
        if (!node.isObject()) {
            throw new InvalidRulesException(where + ": must be a mapping");
        }
        Set<String> allowed = new LinkedHashSet<>(RULE_FIELDS);
        if (builtin) {
            allowed.addAll(BUILTIN_RULE_FIELDS);
        }
        checkFields(node, allowed, where);

        String path = text(node, "path", where, true);
        List<String> pattern = pattern(path, where);
        List<String> methods = methods(node.get("methods"), where);
        String name = String.join(",", methods) + " " + path;
        where = where + " (" + quote(name) + ")";

        String categoryText = text(node, "category", where, true);
        Category category = switch (categoryText) {
            case "open" -> Category.OPEN;
            case "frozen" -> Category.FROZEN;
            default -> throw new InvalidRulesException(where + ": unknown category " + quote(categoryText) + "; use open or frozen");
        };

        boolean ownFields = node.has("status") || node.has("message") || node.has("mediaType") || node.has("body");
        boolean named = node.has("response");
        if (category == Category.OPEN && (ownFields || named)) {
            throw new InvalidRulesException(where + ": an open rule sets no response, status, message, mediaType or body");
        }
        if (named && ownFields) {
            throw new InvalidRulesException(where + ": sets a response name and its own status, message, mediaType or body, not both");
        }
        Response response = Response.NONE;
        if (named) {
            String responseName = text(node, "response", where, true);
            response = responses.get(responseName);
            if (response == null) {
                throw new InvalidRulesException(where + ": names an unknown response " + quote(responseName));
            }
        } else if (ownFields) {
            response = response(node, where);
        }

        String code = null;
        String errorStyle = null;
        if (builtin) {
            code = node.has("code") ? text(node, "code", where, true) : null;
            errorStyle = node.has("errorStyle") ? text(node, "errorStyle", where, true) : null;
            if (errorStyle != null && !ERROR_STYLES.contains(errorStyle)) {
                throw new InvalidRulesException(where + ": unknown errorStyle " + quote(errorStyle) + "; use oauth");
            }
            if (category == Category.OPEN && (code != null || errorStyle != null)) {
                throw new InvalidRulesException(where + ": an open rule sets no code or errorStyle");
            }
        }
        return new Rule(name, methods, pattern, category, response, code, errorStyle);
    }

    private static Response response(JsonNode node, String where) {
        Integer status = null;
        if (node.has("status")) {
            JsonNode value = node.get("status");
            if (!value.isInt() || value.intValue() < 400 || value.intValue() > 599) {
                throw new InvalidRulesException(where + ": status must be an integer from 400 to 599, not " + quote(value.asText()));
            }
            status = value.intValue();
        }
        String message = node.has("message") ? text(node, "message", where, false) : null;
        String mediaType = node.has("mediaType") ? text(node, "mediaType", where, false) : null;
        String body = node.has("body") ? text(node, "body", where, false) : null;
        if ((mediaType == null) != (body == null)) {
            throw new InvalidRulesException(where + ": mediaType and body come together");
        }
        return new Response(status, message, mediaType, body);
    }

    private static List<String> pattern(String path, String where) {
        if (!path.startsWith("/")) {
            throw new InvalidRulesException(where + ": path " + quote(path) + " must start with /");
        }
        String[] parts = path.substring(1).split("/", -1);
        List<String> pattern = new ArrayList<>();
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty()) {
                throw new InvalidRulesException(where + ": path " + quote(path) + " has an empty segment");
            }
            if (part.contains(REST)) {
                if (!part.equals(REST) || i != parts.length - 1) {
                    throw new InvalidRulesException(where + ": path " + quote(path) + " has ** anywhere but alone as its last segment");
                }
            } else if ((part.contains("{") || part.contains("}")) && !PARAMETER.matcher(part).matches()) {
                throw new InvalidRulesException(where + ": path " + quote(path) + " has the malformed parameter segment " + quote(part));
            }
            pattern.add(part);
        }
        return List.copyOf(pattern);
    }

    private static boolean isParameter(String segment) {
        return segment.startsWith("{");
    }

    private static List<String> methods(JsonNode node, String where) {
        if (node == null || node.isNull()) {
            return WRITE_METHODS;
        }
        if (!node.isArray() || node.isEmpty()) {
            throw new InvalidRulesException(where + ": methods must be a non-empty list of " + String.join(", ", WRITE_METHODS));
        }
        Set<String> given = new LinkedHashSet<>();
        for (JsonNode method : node) {
            String value = method.isTextual() ? method.textValue().toUpperCase(Locale.ROOT) : "";
            if (!WRITE_METHODS.contains(value)) {
                throw new InvalidRulesException(where + ": unknown method " + quote(method.asText()) + "; use " + String.join(", ", WRITE_METHODS));
            }
            given.add(value);
        }
        return WRITE_METHODS.stream().filter(given::contains).toList();
    }

    private static String text(JsonNode node, String field, String where, boolean required) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            if (required) {
                throw new InvalidRulesException(where + ": " + field + " is missing");
            }
            return null;
        }
        if (!value.isTextual()) {
            throw new InvalidRulesException(where + ": " + field + " must be a string");
        }
        return value.textValue();
    }

    private static void checkFields(JsonNode node, Set<String> allowed, String where) {
        for (var fields = node.fieldNames(); fields.hasNext();) {
            String field = fields.next();
            if (!allowed.contains(field)) {
                throw new InvalidRulesException(where + ": unknown field " + quote(field));
            }
        }
    }

    private static JsonNode readTree(byte[] content) {
        YAMLFactory factory = YAMLFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
        try (YAMLParser parser = factory.createParser(content)) {
            while (parser.nextToken() != null) {
                if (parser.getObjectId() != null || parser.isCurrentAlias()) {
                    throw new InvalidRulesException("The rules file uses a YAML anchor or alias at line "
                            + parser.currentLocation().getLineNr() + "; name a response under responses instead");
                }
            }
        } catch (IOException e) {
            throw new InvalidRulesException(unparsable(e), e);
        }
        try (JsonParser parser = factory.createParser(content)) {
            JsonNode root = new ObjectMapper(factory).readTree(parser);
            return root == null || root.getNodeType() == JsonNodeType.MISSING ? null : root;
        } catch (IOException e) {
            throw new InvalidRulesException(unparsable(e), e);
        }
    }

    private static String unparsable(IOException e) {
        String message = e instanceof JsonProcessingException j ? j.getOriginalMessage() : e.getMessage();
        var location = e instanceof JsonProcessingException j ? j.getLocation() : null;
        return "The rules file is not valid YAML"
                + (location != null && location.getLineNr() > 0 ? " at line " + location.getLineNr() : "") + ": " + quote(message);
    }

    private static InvalidRulesException tooLarge() {
        return new InvalidRulesException("The rules file is larger than 1 MiB");
    }

    private static String quote(String value) {
        return LogValues.quote(value, QUOTE_LIMIT);
    }

    private static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
