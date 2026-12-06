// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.keycloak.models.ModelDuplicateException;
import org.keycloak.models.ModelException;
import org.keycloak.switchyard.spi.apply.ApplyResource.Refusal;

class ApplyResourceTest {

    // R-APL-32: a model exception may be a race that one more attempt fixes
    @Test
    void modelExceptionIsRetried() {
        assertEquals(new Refusal(409, "apply_retry"), Refusal.of(new ModelException("could not add user u to organization o")));
    }

    // R-APL-32: a duplicate and an item that does not apply stay so on a retry
    @Test
    void duplicateAndNotApplicableAreRejected() {
        assertEquals(new Refusal(422, "not_applicable"), Refusal.of(new ModelDuplicateException("exists")));
        assertEquals(new Refusal(422, "not_applicable"), Refusal.of(new NotApplicableException("user u does not exist")));
    }
}
