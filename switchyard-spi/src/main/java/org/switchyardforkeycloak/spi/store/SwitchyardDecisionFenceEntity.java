// SPDX-License-Identifier: Apache-2.0
package org.switchyardforkeycloak.spi.store;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * The highest generation the controller fenced on this cluster; a commit or copy at or below it is refused (R-PRX-163).
 * The changelog inserts its only row, so it exists, and can be locked, before the cluster stores any decision.
 */
@Entity
@Table(name = "SWITCHYARD_DECISION_FENCE")
public class SwitchyardDecisionFenceEntity {

    public static final short SINGLETON = 0;

    @Id
    @Column(name = "ID")
    private short id;

    @Column(name = "GENERATION", nullable = false)
    private long generation;

    public short getId() {
        return id;
    }

    public void setId(short id) {
        this.id = id;
    }

    public long getGeneration() {
        return generation;
    }

    public void setGeneration(long generation) {
        this.generation = generation;
    }
}
