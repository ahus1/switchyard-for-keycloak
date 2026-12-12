// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.proxy.common.Mode;

/** The counts that a proxy reports in its poll are bounded however many keys clients make it count (R-STA-18, R-PRE-12). */
class ProxyCountersTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void keepsAThousandKeysAndFoldsTheRestIntoOtherWithoutLosingACount() {
        var unknown = new LinkedHashMap<String, Long>();
        for (int i = 0; i < 1_005; i++) {
            unknown.put("POST /k" + i, 2L);
        }
        var counters = ProxyCounters.of(Map.of(), Map.of(), null, unknown);
        assertEquals(1_001, counters.unknown().size());
        assertEquals(10L, counters.unknown().get(ProxyCounters.OTHER));
        assertEquals(2_010L, counters.unknown().values().stream().mapToLong(Long::longValue).sum());
    }

    @Test
    void roundTripsAndRefusesMoreThanTheLimits() {
        var counters = ProxyCounters.of(Map.of("GREEN", new ProxyCounters.Target(3, 2, 1)), Map.of("UNKNOWN_WRITE", 4L), Instant.parse("2026-01-01T00:00:00Z"), Map.of("POST /a", 5L));
        assertEquals(counters, ProxyCounters.fromJson(MAPPER.valueToTree(counters.toJson(MAPPER))));
        var tooMany = MAPPER.createObjectNode();
        var unknown = tooMany.putObject("unknown");
        for (int i = 0; i <= ProxyCounters.MAX_UNKNOWN_KEYS; i++) {
            unknown.put("k" + i, 1);
        }
        assertThrows(IllegalArgumentException.class, () -> ProxyCounters.fromJson(tooMany));
    }

    @Test
    void theWorstCaseSampleAndTheLargestRulesTextFitThePollBodyLimit() throws Exception {
        var unknown = new LinkedHashMap<String, Long>();
        for (int i = 0; i < 1_001; i++) {
            unknown.put(String.format("%03d", i) + "\u0001".repeat(ProxyCounters.MAX_KEY_CHARS - 3), Long.MAX_VALUE);
        }
        var counters = ProxyCounters.of(Map.of(), Map.of(), null, unknown);
        assertEquals(1_001, counters.unknown().size());
        var state = new AppliedState(Mode.BLUE, true, "0".repeat(64), "\u0001".repeat(ControllerProtocol.MAX_RULES_BYTES));
        var body = MAPPER.createObjectNode().put("session", Long.MAX_VALUE).put("sampleCounter", Long.MAX_VALUE).put("appliedVersion", Long.MAX_VALUE);
        body.set("applied", ControllerClient.appliedNode(state, null));
        body.set("counters", counters.toJson(MAPPER));
        int bytes = body.toString().getBytes(StandardCharsets.UTF_8).length;
        assertTrue(bytes > 6 * ControllerProtocol.MAX_RULES_BYTES + 6 * 200 * 1_000, bytes + " bytes escape fully");
        assertTrue(bytes <= ControllerProtocol.MAX_POLL_BODY_BYTES, bytes + " bytes");
        assertEquals(counters, ProxyCounters.fromJson(MAPPER.readTree(body.toString()).path("counters")));
    }
}
