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

/**
 * The terminal outcome of an obligation of a split group, recorded apart from its pending siblings; instants are UTC epoch milliseconds.
 */
@Entity
@Table(name = "SWITCHYARD_OUTCOME")
@IdClass(SwitchyardOutcomeEntity.Key.class)
public class SwitchyardOutcomeEntity {

    @Id
    @Column(name = "ORIGINAL_GROUP_ID", length = 36)
    private String originalGroupId;

    @Id
    @Column(name = "OBLIGATION_ID", length = 36)
    private String obligationId;

    @Enumerated(EnumType.STRING)
    @Column(name = "OUTCOME", nullable = false, length = 16)
    private Outcome outcome;

    @Column(name = "REASON", length = 64)
    private String reason;

    @Column(name = "RECORDED_AT", nullable = false)
    private long recordedAt;

    public String getOriginalGroupId() {
        return originalGroupId;
    }

    public void setOriginalGroupId(String originalGroupId) {
        this.originalGroupId = originalGroupId;
    }

    public String getObligationId() {
        return obligationId;
    }

    public void setObligationId(String obligationId) {
        this.obligationId = obligationId;
    }

    public Outcome getOutcome() {
        return outcome;
    }

    public void setOutcome(Outcome outcome) {
        this.outcome = outcome;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    public long getRecordedAt() {
        return recordedAt;
    }

    public void setRecordedAt(long recordedAt) {
        this.recordedAt = recordedAt;
    }

    /** The composite primary key. */
    public static class Key implements Serializable {

        private String originalGroupId;
        private String obligationId;

        public Key() {
        }

        public Key(String originalGroupId, String obligationId) {
            this.originalGroupId = originalGroupId;
            this.obligationId = obligationId;
        }

        @Override
        public boolean equals(Object o) {
            return this == o || o instanceof Key other && Objects.equals(originalGroupId, other.originalGroupId) && Objects.equals(obligationId, other.obligationId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(originalGroupId, obligationId);
        }
    }
}
