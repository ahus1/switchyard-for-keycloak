// SPDX-License-Identifier: Apache-2.0
package org.switchyardforkeycloak.spi.store;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * One of the fixed stripes that serialize the apply and the local writer of a single-use key, chosen by a hash of the key (D-390).
 * The changelog inserts one row per stripe.
 */
@Entity
@Table(name = "SWITCHYARD_KEY_STRIPE")
public class SwitchyardKeyStripeEntity {

    /** The number of stripes. */
    public static final int COUNT = 256;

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
