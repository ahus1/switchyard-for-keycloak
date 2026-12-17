// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class SandboxPortsTest {

    @Test
    void theWholeBlockMustBeOutsideTheEphemeralRange() {
        assertEquals(65501, SandboxIT.freePorts(1030, 65500, port -> true));
    }

    @Test
    void anOccupiedPortInsideTheBlockIsSkipped() {
        assertEquals(1030, SandboxIT.freePorts(32768, 60999, port -> port != 1029));
    }

    @Test
    void failsWhenNoNonEphemeralBlockExists() {
        assertThrows(IllegalStateException.class, () -> SandboxIT.freePorts(1024, 65535, port -> true));
    }
}
