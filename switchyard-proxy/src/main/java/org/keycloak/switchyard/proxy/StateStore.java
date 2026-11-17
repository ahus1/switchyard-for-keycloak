// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import org.keycloak.switchyard.common.CaptureState;

import java.time.Instant;

/** Holds the proxy's mode, desired capture state and last change, and changes them only by compare-and-set (C-10, C-12, D-77). */
public interface StateStore {

    /**
     * The state of the proxy.
     *
     * @param capture   the desired capture state, or {@code null} while it is unknown (R-PRX-29)
     * @param changedAt when the state last changed, or {@code null} if it never did since the initial state
     * @param changedBy the source of the last change, for example {@code cutover}, or {@code null}
     */
    record State(Mode mode, CaptureState capture, Instant changedAt, String changedBy) {
    }

    State current();

    /**
     * Sets the mode to {@code next} only if it is still {@code expected}; returns whether it did.
     * The capture state stays as it is.
     *
     * @throws StateWriteException if the state could not be persisted; the previous state then remains (R-PRX-32)
     */
    boolean compareAndSet(Mode expected, Mode next, String source);

    /**
     * Sets the desired capture state; the mode stays as it is.
     *
     * @throws StateWriteException if the state could not be persisted; the previous state then remains (R-PRX-32)
     */
    void setCapture(CaptureState next, String source);

    /**
     * Sets the desired capture state only while it is unknown; returns whether it did (R-PRX-29).
     *
     * @throws StateWriteException if the state could not be persisted; the previous state then remains (R-PRX-32)
     */
    boolean adoptCapture(CaptureState next, String source);

    /** The state could not be written. */
    class StateWriteException extends RuntimeException {
        public StateWriteException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
