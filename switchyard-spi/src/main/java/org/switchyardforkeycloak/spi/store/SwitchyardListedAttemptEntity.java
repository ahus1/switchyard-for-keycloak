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
 * An attempt of the other cluster that the confirmation of one of this source's items listed; every copy of it is refused until the other
 * cluster releases the obligation (R-APL-43, R-APL-44). The source cluster is the one that holds the list, so a clone can drop the original's.
 */
@Entity
@Table(name = "SWITCHYARD_LISTED_ATTEMPT")
@IdClass(SwitchyardListedAttemptEntity.Key.class)
public class SwitchyardListedAttemptEntity {

    @Id
    @Column(name = "EPOCH", length = 36)
    private String epoch;

    @Id
    @Column(name = "REALM_ID", length = 36)
    private String realmId;

    @Id
    @Column(name = "ATTEMPT_ID", length = 36)
    private String attemptId;

    @Id
    @Column(name = "OBLIGATION_ID", length = 36)
    private String obligationId;

    @Enumerated(EnumType.STRING)
    @Column(name = "SOURCE_CLUSTER", nullable = false, length = 16)
    private ClusterName sourceCluster;

    @Column(name = "CONFIRMED_OBLIGATION_ID", nullable = false, length = 36)
    private String confirmedObligationId;

    @Column(name = "OWNER_KEY", length = 64)
    private String ownerKey;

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

    public String getAttemptId() {
        return attemptId;
    }

    public void setAttemptId(String attemptId) {
        this.attemptId = attemptId;
    }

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

    public String getConfirmedObligationId() {
        return confirmedObligationId;
    }

    public void setConfirmedObligationId(String confirmedObligationId) {
        this.confirmedObligationId = confirmedObligationId;
    }

    public String getOwnerKey() {
        return ownerKey;
    }

    public void setOwnerKey(String ownerKey) {
        this.ownerKey = ownerKey;
    }

    /** The composite primary key. */
    public static class Key implements Serializable {

        private String epoch;
        private String realmId;
        private String attemptId;
        private String obligationId;

        public Key() {
        }

        public Key(String epoch, String realmId, String attemptId, String obligationId) {
            this.epoch = epoch;
            this.realmId = realmId;
            this.attemptId = attemptId;
            this.obligationId = obligationId;
        }

        @Override
        public boolean equals(Object o) {
            return this == o || o instanceof Key other && Objects.equals(epoch, other.epoch) && Objects.equals(realmId, other.realmId) && Objects.equals(attemptId, other.attemptId) && Objects.equals(obligationId, other.obligationId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(epoch, realmId, attemptId, obligationId);
        }
    }
}
