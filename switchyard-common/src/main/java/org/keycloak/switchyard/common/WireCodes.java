// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.Set;

/**
 * The codes of the answers to a batch: a source counts an answer as one of the target's extension, or of the controller, only with the header
 * {@link WireHeaders#SWITCHYARD_VERSION} and one of these codes; any other answer, such as a load balancer's {@code 502}, leaves the outcome
 * unknown (D-387).
 */
public final class WireCodes {

    public static final String INVALID_REQUEST = "invalid_request";
    public static final String INVALID_BATCH = "invalid_batch";
    public static final String EPOCH_NOT_ACTIVE = "epoch_not_active";
    public static final String NOT_APPLICABLE = "not_applicable";
    public static final String APPLY_TOO_LATE = "apply_too_late";
    public static final String APPLY_RETRY = "apply_retry";

    /** The apply's codes, in the field {@code error} of its answer. */
    public static final Set<String> APPLY = Set.of(INVALID_REQUEST, INVALID_BATCH, EPOCH_NOT_ACTIVE, NOT_APPLICABLE, APPLY_TOO_LATE, APPLY_RETRY,
            CrossingChange.Refusal.ERROR, MissingReference.Refusal.ERROR);

    /** The controller's refusals of a batch, in the field {@code code} of its answer. */
    public static final Set<String> INGEST = Set.of("VERSION_MISMATCH", "EPOCH_MISMATCH", "ACCEPT_BY_PASSED", "QUEUE_CHANGED", "QUEUE_FULL", "BATCH_TOO_LARGE");

    private WireCodes() {
    }
}
