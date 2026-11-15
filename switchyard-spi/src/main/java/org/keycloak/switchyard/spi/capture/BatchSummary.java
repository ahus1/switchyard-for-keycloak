// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.util.List;
import java.util.UUID;

import org.keycloak.switchyard.common.GrantRevoke;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserLogout;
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
            case SessionSync s -> "SESSION_SYNC " + s.sessionId() + offline(s.offline());
            // R-SPI-21: the user, if the source found it
            case SessionLogout l -> "SESSION_LOGOUT " + l.sessionId() + offline(l.offline()) + (l.userId() == null ? "" : " of " + l.userId());
            case UserDelete d -> "USER_DELETE " + d.userId();
            case UserLogout l -> "USER_LOGOUT " + l.userId();
            case GrantRevoke g -> "GRANT_REVOKE " + g.userId() + " " + g.clientId();
        };
    }

    private static String offline(Boolean offline) {
        return Boolean.TRUE.equals(offline) ? " offline" : "";
    }

    @Override
    public String toString() {
        return "batch " + batchId + " of realm " + realm + " with " + items;
    }
}
