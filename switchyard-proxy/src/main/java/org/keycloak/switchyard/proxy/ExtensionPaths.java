// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Recognizes the paths of the Switchyard extension's endpoints in every form Keycloak resolves to them (R-PRX-39, R-PRX-40, D-85):
 * percent-decoded, without dot segments, with repeated slashes collapsed and without path parameters.
 * A path matches when it does so whether encoded slashes split the path or not.
 */
final class ExtensionPaths {

    private static final String SEGMENT = "switchyard";

    /** The path does not decode. */
    static final class MalformedPathException extends Exception {
        MalformedPathException() {
            super("malformed percent-encoding");
        }
    }

    private ExtensionPaths() {
    }

    /** Returns whether the raw path (without a query) is one of the extension's, or throws if it does not decode. */
    static boolean matches(String rawPath) throws MalformedPathException {
        // both forms always run, so a path that does not decode answers 400 whatever the other form says
        List<String> decodedSegments = splitThenDecode(rawPath);
        List<String> splitDecoded = split(decode(rawPath));
        return blocked(decodedSegments) | blocked(splitDecoded);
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

    private static boolean blocked(List<String> split) {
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
        return segments.size() >= 3 && segments.get(0).equals("realms") && segments.get(2).equals(SEGMENT)
                || segments.size() >= 4 && segments.get(0).equals("admin") && segments.get(1).equals("realms")
                        && segments.get(3).equals(SEGMENT);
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
