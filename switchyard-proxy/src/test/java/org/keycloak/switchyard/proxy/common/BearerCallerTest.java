// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Base64;
import java.util.Optional;

import org.junit.jupiter.api.Test;

class BearerCallerTest {

    private static String b64(String json) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static String jwt(String payload) {
        return "Bearer " + b64("{\"alg\":\"none\"}") + "." + b64(payload) + ".signature";
    }

    @Test
    void readsOnlyAzpAndSidOfAJwt() {
        assertEquals(Optional.of("caller={\"azp\":\"console\",\"sid\":\"s-1\",\"verified\":false}"),
                BearerCaller.of(jwt("{\"azp\":\"console\",\"sid\":\"s-1\",\"sub\":\"user\",\"email\":\"a@b\"}")));
        assertEquals(Optional.of("caller={\"azp\":null,\"sid\":\"s-1\",\"verified\":false}"), BearerCaller.of(jwt("{\"sid\":\"s-1\"}")));
        assertEquals(Optional.of("caller={\"azp\":\"a\",\"sid\":null,\"verified\":false}"), BearerCaller.of(jwt("{\"azp\":\"a\",\"sid\":5}")));
        assertTrue(BearerCaller.of("bearer " + jwt("{\"azp\":\"a\"}").substring(7)).isPresent(), "the scheme is case-insensitive");
    }

    @Test
    void yieldsNothingForWhatIsNoJwtOfThreeParts() {
        assertTrue(BearerCaller.of(null).isEmpty());
        assertTrue(BearerCaller.of("Basic dXNlcjpwYXNz").isEmpty());
        assertTrue(BearerCaller.of("Bearer opaque-token").isEmpty());
        assertTrue(BearerCaller.of("Bearer a.b.c.d.e").isEmpty(), "a JWE has five parts");
        assertTrue(BearerCaller.of("Bearer a." + b64("{\"azp\":\"x\"}")).isEmpty(), "two parts");
        assertTrue(BearerCaller.of("Bearer h.!!!notbase64.s").isEmpty());
        assertTrue(BearerCaller.of("Bearer h." + b64("not json") + ".s").isEmpty());
        assertTrue(BearerCaller.of(jwt("{\"sub\":\"only\"}")).isEmpty());
        assertTrue(BearerCaller.of(jwt("[1]")).isEmpty());
    }

    @Test
    void yieldsNothingForAnOversizedHeader() {
        String payload = "{\"azp\":\"a\",\"pad\":\"" + "x".repeat(BearerCaller.MAX_HEADER_CHARS) + "\"}";
        assertTrue(BearerCaller.of(jwt(payload)).isEmpty());
    }

    @Test
    void escapesAndCutsValues() {
        String line = BearerCaller.of(jwt("{\"azp\":\"a\\nb\\u001b[31m\\u202eq\\\"\\\\\",\"sid\":\"" + "s".repeat(100) + "\"}")).orElseThrow();
        assertEquals("caller={\"azp\":\"a\\u000ab\\u001b[31m\\u202eq\\\"\\\\\",\"sid\":\"" + "s".repeat(64) + "...\",\"verified\":false}", line);
        assertFalse(line.contains("\n"));
        assertFalse(line.contains("\u001b"));
        assertFalse(line.contains("\u202e"));
    }
}
