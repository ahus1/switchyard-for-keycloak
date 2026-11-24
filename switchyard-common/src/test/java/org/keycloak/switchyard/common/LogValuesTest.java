// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class LogValuesTest {

    @Test
    void escapesQuotesBackslashesAndEverythingOutsidePrintableAscii() throws Exception {
        String value = "a\"b\\c\r\nFAKE LINE\u001b[31mred\u202Eevil\u00e9\uD83D\uDE00";
        String quoted = LogValues.quote(value, 100);
        assertEquals("\"a\\\"b\\\\c\\u000d\\u000aFAKE LINE\\u001b[31mred\\u202eevil\\u00e9\\ud83d\\ude00\"", quoted);
        assertEquals(value, new ObjectMapper().readValue(quoted, String.class), "a JSON string that decodes to the value");
    }

    @Test
    void cutsALongValue() {
        assertEquals("\"abc...\"", LogValues.quote("abcdef", 3));
        assertEquals("\"abc\"", LogValues.quote("abc", 3));
        assertEquals("null", LogValues.quote(null, 3));
    }
}
