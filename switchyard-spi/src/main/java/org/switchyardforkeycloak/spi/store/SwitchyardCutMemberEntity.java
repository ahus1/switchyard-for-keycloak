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
 * An obligation outstanding when its cut was taken.
 */
@Entity
@Table(name = "SWITCHYARD_CUT_MEMBER")
@IdClass(SwitchyardCutMemberEntity.Key.class)
public class SwitchyardCutMemberEntity {

    @Id
    @Column(name = "CUT_ID", length = 36)
    private String cutId;

    @Id
    @Column(name = "OBLIGATION_ID", length = 36)
    private String obligationId;

    public String getCutId() {
        return cutId;
    }

    public void setCutId(String cutId) {
        this.cutId = cutId;
    }

    public String getObligationId() {
        return obligationId;
    }

    public void setObligationId(String obligationId) {
        this.obligationId = obligationId;
    }

    /** The composite primary key. */
    public static class Key implements Serializable {

        private String cutId;
        private String obligationId;

        public Key() {
        }

        public Key(String cutId, String obligationId) {
            this.cutId = cutId;
            this.obligationId = obligationId;
        }

        @Override
        public boolean equals(Object o) {
            return this == o || o instanceof Key other && Objects.equals(cutId, other.cutId) && Objects.equals(obligationId, other.obligationId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(cutId, obligationId);
        }
    }
}
