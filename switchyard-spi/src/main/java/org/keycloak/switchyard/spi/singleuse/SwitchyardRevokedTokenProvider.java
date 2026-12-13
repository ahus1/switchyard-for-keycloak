// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.singleuse;

import org.jboss.logging.Logger;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RevokedTokenProvider;
import org.keycloak.switchyard.spi.capture.CaptureContext;
import org.keycloak.switchyard.spi.capture.Dispatcher;

/**
 * Delegates every call to the revoked-token provider that Keycloak would otherwise use (D-39), and records new revocations
 * in the transaction's batch (R-SPI-41, D-40).
 */
final class SwitchyardRevokedTokenProvider implements RevokedTokenProvider {

    private static final Logger LOG = Logger.getLogger(SwitchyardRevokedTokenProvider.class);

    private final KeycloakSession session;
    private final RevokedTokenProvider delegate;
    private final Dispatcher dispatcher;

    /** @param dispatcher {@code null} without a configuration, which records nothing */
    SwitchyardRevokedTokenProvider(KeycloakSession session, RevokedTokenProvider delegate, Dispatcher dispatcher) {
        this.session = session;
        this.delegate = delegate;
        this.dispatcher = dispatcher;
    }

    @Override
    public boolean put(String id, long lifespanSeconds) {
        boolean stored = delegate.put(id, lifespanSeconds);
        if (stored && dispatcher != null) {
            // The revocation took effect, so a failure to record it must not fail Keycloak's request (C-5).
            try {
                CaptureContext.revokedToken(session, dispatcher, id, lifespanSeconds);
            } catch (RuntimeException e) {
                LOG.error("Could not record a revoked token; fix the cause and resync the affected revocation", e);
            }
        }
        return stored;
    }

    @Override
    public boolean contains(String id) {
        return delegate.contains(id);
    }

    // the session closes the delegate, which it created
    @Override
    public void close() {
    }
}
