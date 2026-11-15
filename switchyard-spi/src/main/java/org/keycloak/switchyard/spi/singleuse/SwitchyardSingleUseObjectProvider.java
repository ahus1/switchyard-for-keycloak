// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.singleuse;

import java.util.Map;

import org.keycloak.models.SingleUseObjectProvider;

/**
 * Delegates every call to the single-use object provider that Keycloak would otherwise use (D-39).
 */
final class SwitchyardSingleUseObjectProvider implements SingleUseObjectProvider {

    private final SingleUseObjectProvider delegate;

    SwitchyardSingleUseObjectProvider(SingleUseObjectProvider delegate) {
        this.delegate = delegate;
    }

    @Override
    public void put(String key, long lifespanSeconds, Map<String, String> notes) {
        delegate.put(key, lifespanSeconds, notes);
    }

    @Override
    public Map<String, String> get(String key) {
        return delegate.get(key);
    }

    @Override
    public Map<String, String> remove(String key) {
        return delegate.remove(key);
    }

    @Override
    public boolean replace(String key, Map<String, String> notes) {
        return delegate.replace(key, notes);
    }

    @Override
    public boolean putIfAbsent(String key, long lifespanInSeconds) {
        return delegate.putIfAbsent(key, lifespanInSeconds);
    }

    @Override
    public boolean contains(String key) {
        return delegate.contains(key);
    }

    // the session closes the delegate, which it created
    @Override
    public void close() {
    }
}
