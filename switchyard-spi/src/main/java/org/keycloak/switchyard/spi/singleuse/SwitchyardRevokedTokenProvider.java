// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.singleuse;

import org.keycloak.models.RevokedTokenProvider;

/**
 * Delegates every call to the revoked-token provider that Keycloak would otherwise use (D-39).
 */
final class SwitchyardRevokedTokenProvider implements RevokedTokenProvider {

    private final RevokedTokenProvider delegate;

    SwitchyardRevokedTokenProvider(RevokedTokenProvider delegate) {
        this.delegate = delegate;
    }

    @Override
    public boolean put(String id, long lifespanSeconds) {
        return delegate.put(id, lifespanSeconds);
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
