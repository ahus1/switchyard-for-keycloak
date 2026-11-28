// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

class TrustedProxiesTest {

    @Test
    void matchesSingleIpv4AddressesAndRanges() {
        TrustedProxies trusted = TrustedProxies.parse(List.of("10.1.2.3", "192.168.0.0/16", "172.16.0.0/12"));
        assertTrue(trusted.contains("10.1.2.3"));
        assertFalse(trusted.contains("10.1.2.4"));
        assertTrue(trusted.contains("192.168.255.1"));
        assertFalse(trusted.contains("192.169.0.1"));
        assertTrue(trusted.contains("172.31.255.255"));
        assertFalse(trusted.contains("172.32.0.0"));
    }

    @Test
    void matchesSingleIpv6AddressesAndRanges() {
        TrustedProxies trusted = TrustedProxies.parse(List.of("2001:db8::1", "fd00::/8", "2001:db8:aa::/47"));
        assertTrue(trusted.contains("2001:db8:0:0:0:0:0:1"));
        assertFalse(trusted.contains("2001:db8::2"));
        assertTrue(trusted.contains("fdff:ffff::1"));
        assertFalse(trusted.contains("fe00::1"));
        assertTrue(trusted.contains("2001:db8:ab:ffff::1"));
        assertFalse(trusted.contains("2001:db8:ac::1"));
    }

    @Test
    void separatesFamiliesAndMapsIpv4MappedAddresses() {
        TrustedProxies trusted = TrustedProxies.parse(List.of("0.0.0.0/0"));
        assertTrue(trusted.contains("8.8.8.8"));
        assertTrue(trusted.contains("::ffff:8.8.8.8"));
        assertFalse(trusted.contains("::1"));
        assertTrue(TrustedProxies.parse(List.of("::/0")).contains("::1"));
        assertFalse(TrustedProxies.parse(List.of("::/0")).contains("8.8.8.8"));
    }

    @Test
    void neverMatchesNamesOrMalformedAddresses() {
        TrustedProxies trusted = TrustedProxies.parse(List.of("0.0.0.0/0", "::/0"));
        for (String value : new String[] {null, "", "localhost", "unknown", "_hidden", "1.2.3", "1.2.3.256", "[::1]", "::1%lo", "1.2.3.4:80"}) {
            assertFalse(trusted.contains(value), String.valueOf(value));
        }
        assertNull(TrustedProxies.literal("example.org"));
    }

    @Test
    void rejectsInvalidEntries() {
        for (String entry : List.of("", "proxy.example.org", "10.0.0.0/33", "10.0.0.0/", "10.0.0.0/-1", "::/129", "[::1]", "1.2.3.4/8/8")) {
            assertThrows(IllegalArgumentException.class, () -> TrustedProxies.parse(List.of(entry)), entry);
        }
        assertTrue(TrustedProxies.parse(List.of()).isEmpty());
    }
}
