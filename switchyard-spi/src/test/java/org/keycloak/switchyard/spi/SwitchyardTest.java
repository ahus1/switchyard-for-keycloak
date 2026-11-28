// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class SwitchyardTest {

    // R-STA-9: the build writes the project's version into switchyard.properties
    @Test
    void theVersionIsTheVersionOfTheBuild() {
        assertEquals(System.getProperty("switchyard.build-version"), Switchyard.VERSION);
    }
}
