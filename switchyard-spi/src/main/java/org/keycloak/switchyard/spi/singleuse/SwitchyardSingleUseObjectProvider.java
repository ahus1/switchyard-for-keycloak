// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.singleuse;

import java.util.Map;

import org.keycloak.models.KeycloakSession;
import org.keycloak.models.SingleUseObjectProvider;
import org.keycloak.switchyard.spi.capture.WriterCapture;

/**
 * Delegates every call to the single-use object provider that Keycloak would otherwise use (D-39), and records the writes
 * that took effect as obligations of the writing session's transaction (R-SPI-34, R-SPI-35).
 */
final class SwitchyardSingleUseObjectProvider implements SingleUseObjectProvider {

    private final KeycloakSession session;
    private final SingleUseObjectProvider delegate;
    private final WriterCapture writer;

    /** @param writer {@code null} without a configuration, which records nothing */
    SwitchyardSingleUseObjectProvider(KeycloakSession session, SingleUseObjectProvider delegate, WriterCapture writer) {
        this.session = session;
        this.delegate = delegate;
        this.writer = writer;
    }

    @Override
    public void put(String key, long lifespanSeconds, Map<String, String> notes) {
        SingleUseWrites.lock(session, writer, key);
        delegate.put(key, lifespanSeconds, notes);
        SingleUseWrites.put(session, writer, key, lifespanSeconds, notes);
    }

    @Override
    public Map<String, String> get(String key) {
        return delegate.get(key);
    }

    @Override
    public Map<String, String> remove(String key) {
        SingleUseWrites.lock(session, writer, key);
        Map<String, String> removed = delegate.remove(key);
        if (removed != null) {
            SingleUseWrites.remove(session, writer, key);
        }
        return removed;
    }

    @Override
    public boolean replace(String key, Map<String, String> notes) {
        SingleUseWrites.lock(session, writer, key);
        boolean replaced = delegate.replace(key, notes);
        if (replaced) {
            SingleUseWrites.replace(session, writer, key, notes);
        }
        return replaced;
    }

    @Override
    public boolean putIfAbsent(String key, long lifespanInSeconds) {
        SingleUseWrites.lock(session, writer, key);
        boolean stored = delegate.putIfAbsent(key, lifespanInSeconds);
        if (stored) {
            SingleUseWrites.putIfAbsent(session, writer, key, lifespanInSeconds);
        }
        return stored;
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
