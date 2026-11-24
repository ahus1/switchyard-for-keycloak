// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

/**
 * Writes a value that a caller or a client can influence into a log line as a bounded JSON string (CA-24, D-203).
 * Every character outside printable ASCII is escaped, so line breaks, terminal escape sequences and bidirectional controls cannot forge or hide log content.
 */
public final class LogValues {

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private LogValues() {
    }

    /** The value as a JSON string of at most {@code maxLength} characters of the value, followed by {@code ...} when cut; {@code null} for a null value. */
    public static String quote(String value, int maxLength) {
        if (value == null) {
            return "null";
        }
        boolean cut = value.length() > maxLength;
        int length = cut ? maxLength : value.length();
        StringBuilder out = new StringBuilder(length + 8).append('"');
        for (int i = 0; i < length; i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\') {
                out.append('\\').append(c);
            } else if (c >= 0x20 && c < 0x7f) {
                out.append(c);
            } else {
                out.append("\\u").append(HEX[c >> 12 & 0xf]).append(HEX[c >> 8 & 0xf]).append(HEX[c >> 4 & 0xf]).append(HEX[c & 0xf]);
            }
        }
        if (cut) {
            out.append("...");
        }
        return out.append('"').toString();
    }
}
