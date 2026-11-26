// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.singleuse;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class AssertionKeysTest {

    @Test
    void aRecordWithoutNotesFromBefore267IsAlsoStoredUnderEachPrefix() {
        List<String> keys = AssertionKeys.keys("abc", null, "26.6.4", true);
        assertEquals(6, keys.size());
        assertEquals("abc", keys.get(0));
        assertEquals("jwtclientsecretvalidator:abc", keys.get(2));
    }

    @Test
    void aRecordOfTheSameFormatWithNotesOrOfAnUnknownVersionKeepsItsKey() {
        assertEquals(List.of("abc"), AssertionKeys.keys("abc", null, "26.8.2", true));
        assertEquals(List.of("abc"), AssertionKeys.keys("abc", Map.of("n", "v"), "26.6.4", true));
        assertEquals(List.of("abc"), AssertionKeys.keys("abc", null, "nightly", true));
        assertEquals(List.of("abc"), AssertionKeys.keys("abc", null, "26.6.4", false));
    }

    @Test
    void aPrefixedKeyIsAlsoStoredWithoutItsPrefixBefore267() {
        assertEquals(List.of("idjwtauthorizationgrantvalidator:abc", "abc"),
                AssertionKeys.keys("idjwtauthorizationgrantvalidator:abc", null, "26.8.2", false));
        assertEquals(List.of("othervalidator:abc"), AssertionKeys.keys("othervalidator:abc", null, "26.8.2", false));
    }
}
