// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import org.keycloak.events.EventListenerProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.switchyard.spi.Switchyard;

/**
 * Marks the thread while an apply's Keycloak session writes, so the replicated changes are not recorded and sent back (C-7, D-184); the mark
 * ends when the session's event listener closes, after Keycloak has written the sessions.
 */
public final class Applying {

    private static final ThreadLocal<KeycloakSession> APPLYING = new ThreadLocal<>();

    private Applying() {
    }

    /** Marks the thread for {@code session}; creating the event listener lets the session's close end the mark. */
    public static void mark(KeycloakSession session) {
        APPLYING.set(session);
        session.getProvider(EventListenerProvider.class, Switchyard.PROVIDER_ID);
    }

    /** Whether an apply on this thread writes now, also through a Keycloak session of its own (D-184). */
    static boolean onThread() {
        return APPLYING.get() != null;
    }

    /** Ends the mark if {@code session} set it. */
    public static void closed(KeycloakSession session) {
        if (APPLYING.get() == session) {
            APPLYING.remove();
        }
    }
}
