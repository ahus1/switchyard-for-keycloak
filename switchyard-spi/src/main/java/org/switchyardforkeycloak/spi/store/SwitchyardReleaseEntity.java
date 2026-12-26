// SPDX-License-Identifier: Apache-2.0
package org.switchyardforkeycloak.spi.store;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.keycloak.switchyard.common.ClusterName;

/**
 * A retired obligation of this source whose receipt the other cluster may delete, sent in a release once due (R-SPI-125, D-391).
 * It is due no earlier than the retry fence of the attempt it retired, so a copy still in transit finds its receipt.
 */
@Entity
@Table(name = "SWITCHYARD_RELEASE")
public class SwitchyardReleaseEntity {

    @Id
    @Column(name = "OBLIGATION_ID", length = 36)
    private String obligationId;

    @Enumerated(EnumType.STRING)
    @Column(name = "SOURCE_CLUSTER", nullable = false, length = 16)
    private ClusterName sourceCluster;

    @Column(name = "EPOCH", nullable = false, length = 36)
    private String epoch;

    @Column(name = "REALM_ID", nullable = false, length = 36)
    private String realmId;

    @Column(name = "RETIRED_AT", nullable = false)
    private long retiredAt;

    @Column(name = "DUE_AT", nullable = false)
    private long dueAt;

    public String getObligationId() {
        return obligationId;
    }

    public void setObligationId(String obligationId) {
        this.obligationId = obligationId;
    }

    public ClusterName getSourceCluster() {
        return sourceCluster;
    }

    public void setSourceCluster(ClusterName sourceCluster) {
        this.sourceCluster = sourceCluster;
    }

    public String getEpoch() {
        return epoch;
    }

    public void setEpoch(String epoch) {
        this.epoch = epoch;
    }

    public String getRealmId() {
        return realmId;
    }

    public void setRealmId(String realmId) {
        this.realmId = realmId;
    }

    public long getRetiredAt() {
        return retiredAt;
    }

    public void setRetiredAt(long retiredAt) {
        this.retiredAt = retiredAt;
    }

    public long getDueAt() {
        return dueAt;
    }

    public void setDueAt(long dueAt) {
        this.dueAt = dueAt;
    }
}
