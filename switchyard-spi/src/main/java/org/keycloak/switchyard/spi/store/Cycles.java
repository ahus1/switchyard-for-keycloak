// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.store;

import org.jboss.logging.Logger;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.switchyard.common.ClusterName;

/**
 * Runs {@link CycleStore} in transactions of their own: the isolation of a clone at startup before apply accepts batches, and the cleanup of
 * ended cycles at startup, after a decision that changed the epoch, and periodically while a pass leaves more (R-SPI-85, R-SPI-105, R-CAP-28).
 */
public final class Cycles {

    private static final Logger LOG = Logger.getLogger(Cycles.class);
    private static final int LIMIT = 1000;
    private static final int MAX_PASSES = 10;

    private Cycles() {
    }

    /** Turns the work this database inherited from the other source into receipts; a failure leaves it, as no dispatch selects it. */
    public static void isolate(KeycloakSessionFactory factory, ClusterName self) {
        try {
            int copied = KeycloakModelUtils.runJobInTransactionWithResult(factory,
                    session -> CycleStore.isolateClone(session.getProvider(JpaConnectionProvider.class).getEntityManager(), self));
            if (copied > 0) {
                LOG.infof("Switchyard turned %d outbox entries of the other cluster, which this database inherited, into receipts", copied);
            }
        } catch (RuntimeException e) {
            LOG.warnf("Cannot isolate the outbox entries of the other cluster: %s", e.toString());
        }
    }

    /** Removes the work of ended cycles in bounded passes; returns whether more remains for a later call. */
    public static boolean clean(KeycloakSessionFactory factory) {
        try {
            CycleStore.Pass pass = CycleStore.clean(work -> KeycloakModelUtils.runJobInTransactionWithResult(factory,
                    session -> work.apply(session.getProvider(JpaConnectionProvider.class).getEntityManager())), LIMIT, MAX_PASSES);
            return pass.more();
        } catch (RuntimeException e) {
            LOG.warnf("Cannot remove the work of ended Switchyard cycles, a later pass retries: %s", e.toString());
            return true;
        }
    }
}
