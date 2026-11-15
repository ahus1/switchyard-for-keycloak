// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ResyncRequest;

/** R-RSY-4; the endpoint and its authorization are covered on the containers by {@code ResyncIT}. */
class ResyncTest {

    @Test
    void requestWithinTheMaximumIsValid() {
        assertNull(Resync.validate(new ResyncRequest(List.of("u1"), List.of(new ResyncRequest.Session("s1", null))), 2));
    }

    @Test
    void emptyOversizedAndBlankRequestsAreRejected() {
        assertEquals("the request names no users, sessions or revoked tokens", Resync.validate(new ResyncRequest(null, List.of()), 2));
        assertEquals("the request names 3 entries, more than the maximum of 2",
                Resync.validate(new ResyncRequest(List.of("u1", "u2"), List.of(new ResyncRequest.Session("s1", "u1"))), 2));
        assertEquals("the request names a user or session without an ID",
                Resync.validate(new ResyncRequest(List.of(), List.of(new ResyncRequest.Session(" ", "u1"))), 2));
    }

    // R-RSY-5
    @Test
    void revokedTokensAloneAreValidAndCountTowardsTheMaximum() {
        assertNull(Resync.validate(new ResyncRequest(List.of(), List.of(), List.of(new ResyncRequest.RevokedToken("t1", 1L))), 2));
        assertEquals("the request names 3 entries, more than the maximum of 2", Resync.validate(new ResyncRequest(List.of("u1"), List.of(),
                List.of(new ResyncRequest.RevokedToken("t1", 1L), new ResyncRequest.RevokedToken("t2", 1L))), 2));
        assertEquals("the request names a revoked token without an ID or expiry time",
                Resync.validate(new ResyncRequest(null, null, List.of(new ResyncRequest.RevokedToken("t1", null))), 2));
    }
}
