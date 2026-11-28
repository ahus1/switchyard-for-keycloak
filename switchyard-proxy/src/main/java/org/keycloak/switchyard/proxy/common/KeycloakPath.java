// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The forms of a raw request path that Keycloak may resolve to an endpoint (R-PRX-39, R-PRX-40, R-PRX-58, D-85):
 * percent-decoded, without dot segments, with repeated slashes collapsed and without path parameters.
 * Segments keep their case, as Keycloak compares them case-sensitively.
 */
public final class KeycloakPath {

    /** The path does not decode. */
    public static final class MalformedPathException extends Exception {
        MalformedPathException() {
            super("malformed percent-encoding");
        }
    }

    private KeycloakPath() {
    }

    /**
     * Returns the normalized segments of the path split then decoded and of the path decoded then split, in this order;
     * an encoded slash splits a segment only in the second.
     * Both forms always run, so a path that does not decode throws whatever the other form says.
     */
    public static List<List<String>> forms(String rawPath) throws MalformedPathException {
        List<String> splitDecoded = normalize(splitThenDecode(rawPath));
        List<String> decodedSplit = normalize(split(decode(rawPath)));
        return List.of(splitDecoded, decodedSplit);
    }

    private static List<String> splitThenDecode(String path) throws MalformedPathException {
        List<String> segments = new ArrayList<>();
        for (String segment : path.split("/", -1)) {
            segments.add(decode(withoutParameters(segment)));
        }
        return segments;
    }

    private static List<String> split(String path) {
        List<String> segments = new ArrayList<>();
        for (String segment : path.split("/", -1)) {
            segments.add(withoutParameters(segment));
        }
        return segments;
    }

    private static String withoutParameters(String segment) {
        int semicolon = segment.indexOf(';');
        return semicolon < 0 ? segment : segment.substring(0, semicolon);
    }

    private static List<String> normalize(List<String> split) {
        List<String> segments = new ArrayList<>();
        for (String segment : split) {
            if (segment.isEmpty() || segment.equals(".")) {
                continue;
            }
            if (segment.equals("..")) {
                if (!segments.isEmpty()) {
                    segments.remove(segments.size() - 1);
                }
                continue;
            }
            segments.add(segment);
        }
        return segments;
    }

    private static String decode(String value) throws MalformedPathException {
        if (value.indexOf('%') < 0) {
            return value;
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(value.length());
        for (int i = 0; i < value.length(); ) {
            char c = value.charAt(i);
            if (c == '%') {
                int high = i + 2 < value.length() ? Character.digit(value.charAt(i + 1), 16) : -1;
                int low = i + 2 < value.length() ? Character.digit(value.charAt(i + 2), 16) : -1;
                if (high < 0 || low < 0) {
                    throw new MalformedPathException();
                }
                bytes.write(high << 4 | low);
                i += 3;
            } else {
                int codePoint = value.codePointAt(i);
                bytes.writeBytes(new String(Character.toChars(codePoint)).getBytes(StandardCharsets.UTF_8));
                i += Character.charCount(codePoint);
            }
        }
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toByteArray())).toString();
        } catch (CharacterCodingException e) {
            throw new MalformedPathException();
        }
    }
}
