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
 * An owner that an obligation depends on, such as a user, a session or a hashed single-use key; insert-only, without tails or links (D-366).
 */
@Entity
@Table(name = "SWITCHYARD_OWNER")
@IdClass(SwitchyardOwnerEntity.Key.class)
public class SwitchyardOwnerEntity {

    @Id
    @Column(name = "OWNER_KEY", length = 64)
    private String ownerKey;

    @Id
    @Column(name = "OBLIGATION_ID", length = 36)
    private String obligationId;

    public String getOwnerKey() {
        return ownerKey;
    }

    public void setOwnerKey(String ownerKey) {
        this.ownerKey = ownerKey;
    }

    public String getObligationId() {
        return obligationId;
    }

    public void setObligationId(String obligationId) {
        this.obligationId = obligationId;
    }

    /** The composite primary key. */
    public static class Key implements Serializable {

        private String ownerKey;
        private String obligationId;

        public Key() {
        }

        public Key(String ownerKey, String obligationId) {
            this.ownerKey = ownerKey;
            this.obligationId = obligationId;
        }

        @Override
        public boolean equals(Object o) {
            return this == o || o instanceof Key other && Objects.equals(ownerKey, other.ownerKey) && Objects.equals(obligationId, other.obligationId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(ownerKey, obligationId);
        }
    }
}
