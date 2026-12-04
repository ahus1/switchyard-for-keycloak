// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

/** The extension reads the time from Keycloak's {@code Time}, so the time offsets of the tests, which shift Keycloak's clock, reach it (D-11). */
class ClockTest {

    private static final JavaClasses MAIN = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("org.keycloak.switchyard.spi");

    @Test
    void theExtensionReadsKeycloaksClock() {
        noClasses()
                .should().callMethod(System.class, "currentTimeMillis")
                .orShould().callMethod(java.time.Instant.class, "now")
                .orShould().callMethod(java.time.LocalDateTime.class, "now")
                .orShould().callMethod(java.time.ZonedDateTime.class, "now")
                .orShould().callMethod(java.time.OffsetDateTime.class, "now")
                .orShould().callConstructor(java.util.Date.class)
                .because("a node that reads the system clock ignores the time offsets that shift Keycloak's clock; use org.keycloak.common.util.Time, "
                        + "and System.nanoTime for a duration")
                .check(MAIN);
    }
}
