// SPDX-License-Identifier: Apache-2.0
package org.switchyardforkeycloak.spi.store;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.Nationalized;
import org.keycloak.switchyard.common.ClusterName;

/**
 * One immutable obligation of the local source to deliver an item of a captured transaction (R-SPI-112, D-364).
 * Instants are UTC epoch milliseconds.
 */
@Entity
@Table(name = "SWITCHYARD_OUTBOX")
public class SwitchyardObligationEntity {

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

    @Column(name = "GROUP_ID", nullable = false, length = 36)
    private String groupId;

    @Column(name = "GROUP_POSITION", nullable = false)
    private int groupPosition;

    @Column(name = "BUCKET", nullable = false)
    private short bucket;

    @Column(name = "KIND", nullable = false, length = 64)
    private String kind;

    @Column(name = "OWNER_KEY", length = 64)
    private String ownerKey;

    @Column(name = "CONTAINER_KEY", length = 64)
    private String containerKey;

    @Nationalized
    @Column(name = "SEALED_ITEM")
    private String sealedItem;

    @Nationalized
    @Column(name = "SEALED_HEADER")
    private String sealedHeader;

    @Column(name = "CREATED_AT", nullable = false)
    private long createdAt;

    /** Settle on the outcome of the open send instead of sending it again, unless the outcome is a confirmation (R-APL-42, R-SPI-123). */
    @Column(name = "SETTLE_ON_OUTCOME", nullable = false)
    private boolean settleOnOutcome;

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

    public String getGroupId() {
        return groupId;
    }

    public void setGroupId(String groupId) {
        this.groupId = groupId;
    }

    public int getGroupPosition() {
        return groupPosition;
    }

    public void setGroupPosition(int groupPosition) {
        this.groupPosition = groupPosition;
    }

    public short getBucket() {
        return bucket;
    }

    public void setBucket(short bucket) {
        this.bucket = bucket;
    }

    public String getKind() {
        return kind;
    }

    public void setKind(String kind) {
        this.kind = kind;
    }

    public String getOwnerKey() {
        return ownerKey;
    }

    public void setOwnerKey(String ownerKey) {
        this.ownerKey = ownerKey;
    }

    public String getContainerKey() {
        return containerKey;
    }

    public void setContainerKey(String containerKey) {
        this.containerKey = containerKey;
    }

    public String getSealedItem() {
        return sealedItem;
    }

    public void setSealedItem(String sealedItem) {
        this.sealedItem = sealedItem;
    }

    public String getSealedHeader() {
        return sealedHeader;
    }

    public void setSealedHeader(String sealedHeader) {
        this.sealedHeader = sealedHeader;
    }

    public long getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(long createdAt) {
        this.createdAt = createdAt;
    }

    public boolean isSettleOnOutcome() {
        return settleOnOutcome;
    }

    public void setSettleOnOutcome(boolean settleOnOutcome) {
        this.settleOnOutcome = settleOnOutcome;
    }
}
