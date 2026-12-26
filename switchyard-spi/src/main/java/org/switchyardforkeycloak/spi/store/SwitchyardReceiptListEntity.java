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
 * An attempt of this cluster with an open send that an applied item of the other source replaced, listed in the item's confirmation and
 * stored with its receipt, so every answer to a copy repeats it; deleted with the receipt (R-APL-42, R-APL-44).
 */
@Entity
@Table(name = "SWITCHYARD_RECEIPT_LIST")
@IdClass(SwitchyardReceiptListEntity.Key.class)
public class SwitchyardReceiptListEntity {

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

    @Id
    @Column(name = "ATTEMPT_ID", length = 36)
    private String attemptId;

    @Id
    @Column(name = "LISTED_OBLIGATION_ID", length = 36)
    private String listedObligationId;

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

    public String getAttemptId() {
        return attemptId;
    }

    public void setAttemptId(String attemptId) {
        this.attemptId = attemptId;
    }

    public String getListedObligationId() {
        return listedObligationId;
    }

    public void setListedObligationId(String listedObligationId) {
        this.listedObligationId = listedObligationId;
    }

    /** The composite primary key. */
    public static class Key implements Serializable {

        private String epoch;
        private ClusterName sourceCluster;
        private String realmId;
        private String obligationId;
        private String attemptId;
        private String listedObligationId;

        public Key() {
        }

        public Key(String epoch, ClusterName sourceCluster, String realmId, String obligationId, String attemptId, String listedObligationId) {
            this.epoch = epoch;
            this.sourceCluster = sourceCluster;
            this.realmId = realmId;
            this.obligationId = obligationId;
            this.attemptId = attemptId;
            this.listedObligationId = listedObligationId;
        }

        @Override
        public boolean equals(Object o) {
            return this == o || o instanceof Key other && Objects.equals(epoch, other.epoch) && Objects.equals(sourceCluster, other.sourceCluster) && Objects.equals(realmId, other.realmId) && Objects.equals(obligationId, other.obligationId) && Objects.equals(attemptId, other.attemptId) && Objects.equals(listedObligationId, other.listedObligationId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(epoch, sourceCluster, realmId, obligationId, attemptId, listedObligationId);
        }
    }
}
