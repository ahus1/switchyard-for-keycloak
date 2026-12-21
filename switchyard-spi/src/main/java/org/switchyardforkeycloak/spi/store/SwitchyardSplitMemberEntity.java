// SPDX-License-Identifier: Apache-2.0
package org.switchyardforkeycloak.spi.store;

import java.io.Serializable;
import java.util.Objects;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;

/**
 * An obligation scheduled in a child group after outcomes or administrative actions split its original group (D-364).
 */
@Entity
@Table(name = "SWITCHYARD_SPLIT")
@IdClass(SwitchyardSplitMemberEntity.Key.class)
public class SwitchyardSplitMemberEntity {

    @Id
    @Column(name = "GROUP_ID", length = 36)
    private String groupId;

    @Id
    @Column(name = "OBLIGATION_ID", length = 36)
    private String obligationId;

    public String getGroupId() {
        return groupId;
    }

    public void setGroupId(String groupId) {
        this.groupId = groupId;
    }

    public String getObligationId() {
        return obligationId;
    }

    public void setObligationId(String obligationId) {
        this.obligationId = obligationId;
    }

    /** The composite primary key. */
    public static class Key implements Serializable {

        private String groupId;
        private String obligationId;

        public Key() {
        }

        public Key(String groupId, String obligationId) {
            this.groupId = groupId;
            this.obligationId = obligationId;
        }

        @Override
        public boolean equals(Object o) {
            return this == o || o instanceof Key other && Objects.equals(groupId, other.groupId) && Objects.equals(obligationId, other.obligationId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(groupId, obligationId);
        }
    }
}
