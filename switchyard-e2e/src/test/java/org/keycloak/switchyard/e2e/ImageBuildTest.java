// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.utility.DockerImageName;

class ImageBuildTest {

    @ParameterizedTest
    @ValueSource(strings = { "switchyard-proxy-e2e", "switchyard-ldap-e2e", "switchyard-keycloak-e2e-26.8.2",
            "switchyard-keycloak-sandbox-green-26.8.2:rebuild-1" })
    void independentBuildsKeepTheirRepositoryAndRebuildLabelButNeverShareATag(String name) {
        DockerImageName original = DockerImageName.parse(name);
        DockerImageName first = DockerImageName.parse(SwitchyardEnvironment.imageBuild(name).getDockerImageName());
        DockerImageName second = DockerImageName.parse(SwitchyardEnvironment.imageBuild(name).getDockerImageName());

        assertEquals(original.getUnversionedPart(), first.getUnversionedPart());
        assertEquals(original.getUnversionedPart(), second.getUnversionedPart());
        assertTrue(first.getVersionPart().startsWith(original.getVersionPart() + "-"), first.asCanonicalNameString());
        assertTrue(second.getVersionPart().startsWith(original.getVersionPart() + "-"), second.asCanonicalNameString());
        assertNotEquals(first.asCanonicalNameString(), second.asCanonicalNameString());
    }
}
