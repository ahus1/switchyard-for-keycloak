// SPDX-License-Identifier: Apache-2.0
package org.switchyardforkeycloak.spi.store;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * One of the fixed stripes that fence apply against sleep: an apply locks the stripe of its group, wake and sleep lock all stripes in order.
 * The changelog inserts one row per {@link Buckets bucket}.
 */
@Entity
@Table(name = "SWITCHYARD_EPOCH_GUARD")
public class SwitchyardEpochGuardEntity {

    @Id
    @Column(name = "STRIPE")
    private short stripe;

    public short getStripe() {
        return stripe;
    }

    public void setStripe(short stripe) {
        this.stripe = stripe;
    }
}
