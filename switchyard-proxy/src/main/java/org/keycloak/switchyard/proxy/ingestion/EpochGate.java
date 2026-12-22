// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;

/**
 * Whether the controller may deliver to a target: it is ready and has proven that it belongs to the controller's established recording epoch (R-ING-6).
 * Work for a target that has not joined the epoch stays in its queue under the existing bounds until it joins.
 * Delivery uses it in place of readiness alone; the proof itself, fresh clone evidence, comes from the wake and clone decisions.
 */
public final class EpochGate implements Predicate<ClusterName> {

    private final ReadinessMonitor readiness;
    private final Supplier<String> establishedEpoch;
    private final Map<ClusterName, String> joined = new EnumMap<>(ClusterName.class);

    /** @param establishedEpoch the controller's active recording epoch, or null while it has none established */
    public EpochGate(ReadinessMonitor readiness, Supplier<String> establishedEpoch) {
        this.readiness = Objects.requireNonNull(readiness);
        this.establishedEpoch = Objects.requireNonNull(establishedEpoch);
    }

    /** Records that {@code target} proved it belongs to {@code epoch}. */
    public synchronized void joined(ClusterName target, String epoch) {
        joined.put(target, Objects.requireNonNull(epoch));
    }

    /** Forgets the proof of {@code target}, for example when its evidence is no longer fresh. */
    public synchronized void left(ClusterName target) {
        joined.remove(target);
    }

    /** Whether {@code target} accepts batches of {@code epoch}: the controller's active epoch, which the target proved to have joined (R-ING-11). */
    public boolean ready(ClusterName target, String epoch) {
        return epoch != null && epoch.equals(establishedEpoch.get()) && test(target);
    }

    @Override
    public boolean test(ClusterName target) {
        String epoch = establishedEpoch.get();
        String proven;
        synchronized (this) {
            proven = joined.get(target);
        }
        return epoch != null && epoch.equals(proven) && readiness.isReady(target);
    }
}
