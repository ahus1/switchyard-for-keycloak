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
 * A fixed source cut of outstanding obligations taken for a switch (D-359); instants are UTC epoch milliseconds.
 */
@Entity
@Table(name = "SWITCHYARD_CUT")
public class SwitchyardCutEntity {

    @Id
    @Column(name = "CUT_ID", length = 36)
    private String cutId;

    @Enumerated(EnumType.STRING)
    @Column(name = "SOURCE_CLUSTER", nullable = false, length = 16)
    private ClusterName sourceCluster;

    @Column(name = "EPOCH", nullable = false, length = 36)
    private String epoch;

    @Enumerated(EnumType.STRING)
    @Column(name = "STATE", nullable = false, length = 16)
    private CutState state;

    @Column(name = "CREATED_AT", nullable = false)
    private long createdAt;

    public String getCutId() {
        return cutId;
    }

    public void setCutId(String cutId) {
        this.cutId = cutId;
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

    public CutState getState() {
        return state;
    }

    public void setState(CutState state) {
        this.state = state;
    }

    public long getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(long createdAt) {
        this.createdAt = createdAt;
    }
}
