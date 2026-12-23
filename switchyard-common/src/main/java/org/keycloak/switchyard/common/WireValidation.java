// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Strict checks of a batch that carries the recording epoch, attempt and obligation IDs (R-WIRE-17, R-WIRE-18). */
public final class WireValidation {

    private WireValidation() {
    }

    /**
     * The violations of the strict contract, empty for a valid batch. An administrative resync carries no obligation or group IDs, and an echo no
     * attempt ID.
     */
    public static List<String> strict(SwitchyardBatch batch) {
        List<String> violations = new ArrayList<>();
        if (batch.schemaVersion() != SwitchyardBatch.SCHEMA_VERSION) {
            violations.add("unsupported schemaVersion " + batch.schemaVersion());
        }
        if (batch.recordingEpoch() == null) {
            violations.add("missing recordingEpoch");
        } else if (!isUuid(batch.recordingEpoch())) {
            violations.add("recordingEpoch is not a UUID");
        }
        boolean resync = Boolean.TRUE.equals(batch.resync());
        List<SwitchyardItem> items = batch.items() == null ? List.of() : batch.items();
        // an echo the controller queues back to the source carries no attempt ID, as its delivery resolves no obligation; its items keep theirs
        if (batch.attemptId() == null && (resync || items.isEmpty())) {
            violations.add("missing attemptId");
        }
        for (int i = 0; i < items.size(); i++) {
            SwitchyardItem item = items.get(i);
            if (resync && (item.obligationId() != null || item.groupId() != null)) {
                violations.add("item " + i + " of a resync carries an obligationId or groupId");
            } else if (!resync && (item.obligationId() == null || item.groupId() == null)) {
                violations.add("item " + i + " has no obligationId or groupId");
            }
        }
        return violations;
    }

    private static boolean isUuid(String value) {
        try {
            return UUID.fromString(value).toString().equals(value.toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
