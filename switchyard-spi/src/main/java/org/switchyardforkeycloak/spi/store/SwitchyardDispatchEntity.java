// SPDX-License-Identifier: Apache-2.0
package org.switchyardforkeycloak.spi.store;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.ClusterName;

/**
 * The mutable scheduling row of a group of obligations, at first one per original group (D-364, D-365).
 * {@code DUE_AT} is the only mutable indexed column; instants are UTC epoch milliseconds.
 */
@Entity
@Table(name = "SWITCHYARD_DISPATCH")
public class SwitchyardDispatchEntity {

    @Id
    @Column(name = "GROUP_ID", length = 36)
    private String groupId;

    @Enumerated(EnumType.STRING)
    @Column(name = "SOURCE_CLUSTER", nullable = false, length = 16)
    private ClusterName sourceCluster;

    @Column(name = "EPOCH", nullable = false, length = 36)
    private String epoch;

    @Column(name = "BUCKET", nullable = false)
    private short bucket;

    @Enumerated(EnumType.STRING)
    @Column(name = "STATE", nullable = false, length = 16)
    private DispatchState state;

    @Column(name = "ATTEMPT_ID", length = 36)
    private String attemptId;

    @Enumerated(EnumType.STRING)
    @Column(name = "ROUTE", length = 16)
    private CaptureRoute route;

    @Column(name = "INCARNATION", length = 36)
    private String incarnation;

    @Column(name = "RETRY_FENCE")
    private Long retryFence;

    @Column(name = "DUE_AT")
    private Long dueAt;

    @Column(name = "FAILED_SINCE")
    private Long failedSince;

    @Column(name = "REASON", length = 64)
    private String reason;

    /** When the other cluster last returned the group's attempt, from which its retry time runs; null if it never did (R-SPI-122). */
    @Column(name = "RETURNED_AT")
    private Long returnedAt;

    /** A single-use-only group whose outcome turned out unknown: its obligations get no release when they retire (D-387). */
    @Column(name = "NO_RELEASE", nullable = false)
    private boolean noRelease;

    @Version
    @Column(name = "VERSION", nullable = false)
    private long version;

    public String getGroupId() {
        return groupId;
    }

    public void setGroupId(String groupId) {
        this.groupId = groupId;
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

    public short getBucket() {
        return bucket;
    }

    public void setBucket(short bucket) {
        this.bucket = bucket;
    }

    public DispatchState getState() {
        return state;
    }

    public void setState(DispatchState state) {
        this.state = state;
    }

    public String getAttemptId() {
        return attemptId;
    }

    public void setAttemptId(String attemptId) {
        this.attemptId = attemptId;
    }

    public CaptureRoute getRoute() {
        return route;
    }

    public void setRoute(CaptureRoute route) {
        this.route = route;
    }

    public String getIncarnation() {
        return incarnation;
    }

    public void setIncarnation(String incarnation) {
        this.incarnation = incarnation;
    }

    public Long getRetryFence() {
        return retryFence;
    }

    public void setRetryFence(Long retryFence) {
        this.retryFence = retryFence;
    }

    public Long getDueAt() {
        return dueAt;
    }

    public void setDueAt(Long dueAt) {
        this.dueAt = dueAt;
    }

    public Long getFailedSince() {
        return failedSince;
    }

    public void setFailedSince(Long failedSince) {
        this.failedSince = failedSince;
    }

    public Long getReturnedAt() {
        return returnedAt;
    }

    public void setReturnedAt(Long returnedAt) {
        this.returnedAt = returnedAt;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    public long getVersion() {
        return version;
    }

    public boolean isNoRelease() {
        return noRelease;
    }

    public void setNoRelease(boolean noRelease) {
        this.noRelease = noRelease;
    }
}
