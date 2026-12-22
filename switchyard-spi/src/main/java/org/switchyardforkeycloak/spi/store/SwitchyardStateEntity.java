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
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;

/**
 * The committed routing generation, public destination, capture state and route of the cluster, when they were decided, one row that sleep and upgrades retain (R-CAP-30, D-365).
 * Instants are UTC epoch milliseconds.
 */
@Entity
@Table(name = "SWITCHYARD_STATE")
public class SwitchyardStateEntity {

    /** The ID of the only row. */
    public static final String SINGLETON = "switchyard";

    @Id
    @Column(name = "ID", length = 36)
    private String id;

    @Column(name = "GENERATION", nullable = false)
    private long generation;

    @Enumerated(EnumType.STRING)
    @Column(name = "DESTINATION", nullable = false, length = 16)
    private ClusterName destination;

    @Enumerated(EnumType.STRING)
    @Column(name = "CAPTURE_MODE", nullable = false, length = 16)
    private CaptureState captureMode;

    @Enumerated(EnumType.STRING)
    @Column(name = "ROUTE", nullable = false, length = 16)
    private CaptureRoute route;

    @Column(name = "DECIDED_AT", nullable = false)
    private long decidedAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "ACTIVE_SOURCE", length = 16)
    private ClusterName activeSource;

    @Column(name = "EPOCH", length = 36)
    private String epoch;

    @Column(name = "CLONE_MARKER", length = 36)
    private String cloneMarker;

    @Column(name = "CLONE_MARKED_AT")
    private Long cloneMarkedAt;

    @Column(name = "CLONE_VERIFIED")
    private Boolean cloneVerified;

    /** The database's transaction ID that the clone barrier of this epoch waits past, sampled once (R-CAP-26, A-102). */
    @Column(name = "CLONE_BARRIER_SAMPLE", length = 32)
    private String cloneBarrierSample;

    @Column(name = "CLONE_BARRIER_AT")
    private Long cloneBarrierAt;

    @Column(name = "DRAIN_PHASE", length = 32)
    private String drainPhase;

    @Column(name = "DRAIN_DIRECTION", length = 32)
    private String drainDirection;

    @Column(name = "DRAIN_DEADLINE")
    private Long drainDeadline;

    @Version
    @Column(name = "VERSION", nullable = false)
    private long version;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public long getGeneration() {
        return generation;
    }

    public void setGeneration(long generation) {
        this.generation = generation;
    }

    public ClusterName getDestination() {
        return destination;
    }

    public void setDestination(ClusterName destination) {
        this.destination = destination;
    }

    public CaptureState getCaptureMode() {
        return captureMode;
    }

    public void setCaptureMode(CaptureState captureMode) {
        this.captureMode = captureMode;
    }

    public CaptureRoute getRoute() {
        return route;
    }

    public void setRoute(CaptureRoute route) {
        this.route = route;
    }

    public long getDecidedAt() {
        return decidedAt;
    }

    public void setDecidedAt(long decidedAt) {
        this.decidedAt = decidedAt;
    }

    public ClusterName getActiveSource() {
        return activeSource;
    }

    public void setActiveSource(ClusterName activeSource) {
        this.activeSource = activeSource;
    }

    public String getEpoch() {
        return epoch;
    }

    public void setEpoch(String epoch) {
        this.epoch = epoch;
    }

    public String getCloneMarker() {
        return cloneMarker;
    }

    public void setCloneMarker(String cloneMarker) {
        this.cloneMarker = cloneMarker;
    }

    public Long getCloneMarkedAt() {
        return cloneMarkedAt;
    }

    public void setCloneMarkedAt(Long cloneMarkedAt) {
        this.cloneMarkedAt = cloneMarkedAt;
    }

    public String getCloneBarrierSample() {
        return cloneBarrierSample;
    }

    public void setCloneBarrierSample(String cloneBarrierSample) {
        this.cloneBarrierSample = cloneBarrierSample;
    }

    public Long getCloneBarrierAt() {
        return cloneBarrierAt;
    }

    public void setCloneBarrierAt(Long cloneBarrierAt) {
        this.cloneBarrierAt = cloneBarrierAt;
    }

    public Boolean getCloneVerified() {
        return cloneVerified;
    }

    public void setCloneVerified(Boolean cloneVerified) {
        this.cloneVerified = cloneVerified;
    }

    public String getDrainPhase() {
        return drainPhase;
    }

    public void setDrainPhase(String drainPhase) {
        this.drainPhase = drainPhase;
    }

    public String getDrainDirection() {
        return drainDirection;
    }

    public void setDrainDirection(String drainDirection) {
        this.drainDirection = drainDirection;
    }

    public Long getDrainDeadline() {
        return drainDeadline;
    }

    public void setDrainDeadline(Long drainDeadline) {
        this.drainDeadline = drainDeadline;
    }

    public long getVersion() {
        return version;
    }
}
