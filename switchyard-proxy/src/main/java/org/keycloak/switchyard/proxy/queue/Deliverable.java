// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import java.util.Objects;
import java.util.function.Predicate;

import jakarta.enterprise.context.ApplicationScoped;
import org.keycloak.switchyard.common.ClusterName;

/**
 * Whether the controller may deliver batches to a target now; delivery and ingestion ask it before they send (R-ING-6).
 * It refuses every target until the controller role installs its rule, the epoch gate, which requires a ready target that proved that it belongs to
 * the established recording epoch.
 */
@ApplicationScoped
public class Deliverable implements Predicate<ClusterName> {

    private volatile Predicate<ClusterName> rule = target -> false;

    /** Installs the rule that decides from now on. */
    public void use(Predicate<ClusterName> rule) {
        this.rule = Objects.requireNonNull(rule);
    }

    @Override
    public boolean test(ClusterName target) {
        return rule.test(target);
    }
}
