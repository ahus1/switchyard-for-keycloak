// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

/**
 * The stable codes of the status JSON and of every refusal (R-STA-15, D-175): a script matches a code across releases, never free text.
 * A code serializes as its name; a code is never renamed or reused, and its meaning is documented on the reference page,
 * which a test checks against this enum.
 */
public enum StatusCode {

    /** The cluster's extension and the proxy come from different Switchyard releases. */
    VERSION_MISMATCH(Kind.STATE),
    /** The cluster does not answer on its capture endpoint while Switchyard needs it. */
    NOT_READY(Kind.STATE),
    /** The cluster could not apply one or more batches. */
    FAILED_BATCHES(Kind.STATE),
    /** The cluster reports another capture state than the desired one. */
    CAPTURE_DIFFERS(Kind.STATE),
    /** Batches are queued for the cluster. */
    PENDING_BATCHES(Kind.STATE),

    /** A resync batch came from a cluster that the mode does not route to. */
    RESYNC_WRONG_MODE(Kind.REFUSAL),
    /** The requested mode cannot follow the current one. */
    TRANSITION_NOT_ALLOWED(Kind.REFUSAL),
    /** A cluster does not answer on its capture endpoint. */
    CLUSTER_NOT_READY(Kind.REFUSAL),
    /** A cluster reports the capture state SLEEPING, so a switch would lose changes. */
    CLUSTER_NOT_RECORDING(Kind.REFUSAL),
    /** The queue of the target cluster still holds batches. */
    BACKLOG(Kind.REFUSAL),
    /** Another request changed the mode first. */
    MODE_CHANGED_CONCURRENTLY(Kind.REFUSAL),
    /** The capture state cannot change while draining. */
    CAPTURE_CHANGE_WHILE_DRAINING(Kind.REFUSAL),
    /** A queue cannot be purged while draining. */
    PURGE_WHILE_DRAINING(Kind.REFUSAL),
    /** The queue of the cluster that the mode routes to cannot be purged. */
    PURGE_ROUTED_TARGET(Kind.REFUSAL),
    /** The queue of a ready cluster cannot be purged. */
    PURGE_READY_TARGET(Kind.REFUSAL),
    /** The state file cannot be written, so the proxy keeps the previous state (503). */
    STATE_FILE_NOT_WRITABLE(Kind.REFUSAL),
    /** The queue of the target cluster is full (503). */
    QUEUE_FULL(Kind.REFUSAL);

    /** What a code tells; advice codes join the kinds with the advice of the status (D-174). */
    public enum Kind { STATE, REFUSAL }

    private final Kind kind;

    StatusCode(Kind kind) {
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
