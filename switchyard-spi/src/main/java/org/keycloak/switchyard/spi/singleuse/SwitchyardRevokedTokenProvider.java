// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.singleuse;

import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RevokedTokenProvider;
import org.keycloak.switchyard.spi.capture.WriterCapture;

/**
 * Delegates every call to the revoked-token provider that Keycloak would otherwise use (D-39), and records new revocations
 * as obligations of the transaction (R-SPI-41, D-40).
 */
final class SwitchyardRevokedTokenProvider implements RevokedTokenProvider {

    private final KeycloakSession session;
    private final RevokedTokenProvider delegate;
    private final WriterCapture writer;

    /** @param writer {@code null} without a configuration, which records nothing */
    SwitchyardRevokedTokenProvider(KeycloakSession session, RevokedTokenProvider delegate, WriterCapture writer) {
        this.session = session;
        this.delegate = delegate;
        this.writer = writer;
    }

    @Override
    public boolean put(String id, long lifespanSeconds) {
        boolean stored = delegate.put(id, lifespanSeconds);
        if (stored) {
            SingleUseWrites.revoke(session, writer, id, lifespanSeconds);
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
