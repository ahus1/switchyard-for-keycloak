// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import java.util.List;
import java.util.Set;

import jakarta.persistence.EntityManager;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SwitchyardBatch;

/**
 * How the apply admits a batch: {@link #UNPROTECTED}, the current contract, or the {@link ReceiptGate} with its receipts, which T-432 selects
 * in production and a test-only provider selects until then.
 */
interface Admission {

    /** Admits every batch the current contract accepts and applies all its items. */
    Admission UNPROTECTED = new Admission() {
        @Override
        public List<String> violations(SwitchyardBatch batch, ClusterName self, Long applyBy) {
            return List.of();
        }

        @Override
        public Set<Integer> admit(EntityManager em, String realmId, SwitchyardBatch batch) {
            return Set.of();
        }
    };

    /** The violations of the request before anything opens or applies, empty for a valid one. */
    List<String> violations(SwitchyardBatch batch, ClusterName self, Long applyBy);

    /**
     * Admits the batch in the apply's transaction, after the guard's row locks and before any effect; returns the positions of the items whose
     * effects to skip.
     *
     * @throws ReceiptGate.NotActive when the local cycle does not accept the batch
     */
    Set<Integer> admit(EntityManager em, String realmId, SwitchyardBatch batch);
}
