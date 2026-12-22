// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The active cluster's answer to the controller's poll of the database barrier before the clone-ready marker (R-CAP-26, A-102).
 * The first poll for an epoch samples the database's next transaction ID and stores it with the epoch, so a restart resumes the barrier
 * rather than restarting it; later polls only check it.
 *
 * @param phase whether the barrier still waits, is open, cannot be verified on this database, or is refused
 * @param sampledAt when the cluster stored the sample, in epoch milliseconds; absent without one
 * @param oldestMillis the age of the oldest transaction still in progress that the database shows to Keycloak's role while the barrier waits;
 *                     absent when unknown
 * @param state the stored state afterwards
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CloneBarrierAnswer(Phase phase, Long sampledAt, Long oldestMillis, CaptureRecord state) {

    public enum Phase {
        /** A transaction older than the sample is still in progress. */
        WAITING,
        /** No transaction older than the sample is in progress, so the marker may be stored as verified. */
        OPEN,
        /** The database is not PostgreSQL, so the marker may be stored only as unverified (R-DOC-66). */
        UNVERIFIED,
        /** The cluster does not record the epoch as its original active source, or already holds another marker. */
        REFUSED
    }
}
