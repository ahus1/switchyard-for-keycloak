// SPDX-License-Identifier: Apache-2.0
package org.switchyardforkeycloak.spi.store;

import java.io.Serializable;
import java.util.Objects;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import org.keycloak.switchyard.common.ClusterName;

/**
 * The receipt of an applied obligation of the other source; its key alone decides a duplicate (R-SPI-103).
 */
@Entity
@Table(name = "SWITCHYARD_RECEIPT")
@IdClass(SwitchyardReceiptEntity.Key.class)
public class SwitchyardReceiptEntity {

    @Id
    @Column(name = "EPOCH", length = 36)
    private String epoch;

    @Id
    @Enumerated(EnumType.STRING)
    @Column(name = "SOURCE_CLUSTER", length = 16)
    private ClusterName sourceCluster;

    @Id
    @Column(name = "REALM_ID", length = 36)
    private String realmId;

    @Id
    @Column(name = "OBLIGATION_ID", length = 36)
    private String obligationId;

    public String getEpoch() {
        return epoch;
    }

    public void setEpoch(String epoch) {
        this.epoch = epoch;
    }

    public ClusterName getSourceCluster() {
        return sourceCluster;
    }

    public void setSourceCluster(ClusterName sourceCluster) {
        this.sourceCluster = sourceCluster;
    }

    public String getRealmId() {
        return realmId;
    }

    public void setRealmId(String realmId) {
        this.realmId = realmId;
    }

    public String getObligationId() {
        return obligationId;
    }

    public void setObligationId(String obligationId) {
        this.obligationId = obligationId;
    }

    /** The composite primary key. */
    public static class Key implements Serializable {

        private String epoch;
        private ClusterName sourceCluster;
        private String realmId;
        private String obligationId;

        public Key() {
        }

        public Key(String epoch, ClusterName sourceCluster, String realmId, String obligationId) {
            this.epoch = epoch;
            this.sourceCluster = sourceCluster;
            this.realmId = realmId;
            this.obligationId = obligationId;
        }

        @Override
        public boolean equals(Object o) {
            return this == o || o instanceof Key other && Objects.equals(epoch, other.epoch) && Objects.equals(sourceCluster, other.sourceCluster) && Objects.equals(realmId, other.realmId) && Objects.equals(obligationId, other.obligationId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(epoch, sourceCluster, realmId, obligationId);
        }
    }
}
