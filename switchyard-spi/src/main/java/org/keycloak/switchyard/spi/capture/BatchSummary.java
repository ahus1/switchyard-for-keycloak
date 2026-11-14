// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.util.List;
import java.util.UUID;

import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.UserUpsert;

/**
 * What a log line may say about a batch: its ID, realm and item identifiers, never credential material (R-CFG-4, R-SPI-12).
 */
record BatchSummary(UUID batchId, String realm, List<String> items) {

    static BatchSummary of(UUID batchId, String realm, List<SwitchyardPayload> payloads) {
        return new BatchSummary(batchId, realm, payloads.stream().map(BatchSummary::identify).toList());
    }

    private static String identify(SwitchyardPayload payload) {
        return switch (payload) {
            case UserUpsert u -> "USER_UPSERT " + u.userId();
            case SessionSync s -> "SESSION_SYNC " + s.sessionId();
            case SessionLogout l -> "SESSION_LOGOUT " + l.sessionId();
        };
    }

    @Override
    public String toString() {
        return "batch " + batchId + " of realm " + realm + " with " + items;
    }
}
