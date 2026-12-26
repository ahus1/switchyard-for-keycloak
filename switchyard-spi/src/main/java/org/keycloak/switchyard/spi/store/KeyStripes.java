// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.store;

import java.util.Collection;
import java.util.List;
import java.util.SortedSet;
import java.util.TreeSet;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.LockTimeoutException;
import jakarta.persistence.PessimisticLockException;
import org.keycloak.switchyard.spi.outbox.OwnerKeys;
import org.switchyardforkeycloak.spi.store.SwitchyardKeyStripeEntity;

/**
 * The stripes that serialize the apply and the local writer of a single-use key, as Keycloak keeps the records in a cache and not in a table
 * the apply could lock (D-390, L-43).
 */
public final class KeyStripes {

    /** A stripe that another transaction holds, for a caller that does not wait. */
    public static final class Busy extends RuntimeException {
        Busy(RuntimeException cause) {
            super(cause);
        }
    }

    private KeyStripes() {
    }

    /** The stripe of a single-use key in its wire form, the same on both clusters. */
    public static short of(String wireKey) {
        return (short) Math.floorMod(OwnerKeys.singleUse(wireKey).hashCode(), SwitchyardKeyStripeEntity.COUNT);
    }

    /**
     * Locks the stripes of the keys in stripe order, so two transactions never wait for each other in a cycle.
     *
     * @param wait whether to wait for a stripe that another transaction holds; without waiting a held stripe throws {@link Busy}
     */
    public static void lock(EntityManager em, Collection<String> wireKeys, boolean wait) {
        if (wireKeys.isEmpty()) {
            return;
        }
        SortedSet<Short> stripes = new TreeSet<>();
        wireKeys.forEach(key -> stripes.add(of(key)));
        var query = em.createQuery("SELECT s FROM SwitchyardKeyStripeEntity s WHERE s.stripe IN :stripes ORDER BY s.stripe", SwitchyardKeyStripeEntity.class)
                .setParameter("stripes", stripes)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE);
        if (!wait) {
            query.setHint("jakarta.persistence.lock.timeout", 0);
        }
        List<SwitchyardKeyStripeEntity> locked;
        try {
            locked = query.getResultList();
        } catch (LockTimeoutException | PessimisticLockException e) {
            throw new Busy(e);
        }
        if (locked.size() != stripes.size()) {
            throw new IllegalStateException("the key stripes have " + locked.size() + " of the stripes " + stripes);
        }
    }
}
