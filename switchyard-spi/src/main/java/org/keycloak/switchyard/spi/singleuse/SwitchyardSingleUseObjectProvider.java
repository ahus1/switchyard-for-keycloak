// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.singleuse;

import java.util.Map;

import org.jboss.logging.Logger;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.SingleUseObjectProvider;
import org.keycloak.switchyard.spi.capture.CaptureContext;
import org.keycloak.switchyard.spi.capture.Dispatcher;

/**
 * Delegates every call to the single-use object provider that Keycloak would otherwise use (D-39), and records the writes
 * that took effect into the batch of the writing session's transaction (R-SPI-34, R-SPI-35).
 */
final class SwitchyardSingleUseObjectProvider implements SingleUseObjectProvider {

    private static final Logger LOG = Logger.getLogger(SwitchyardSingleUseObjectProvider.class);

    private final KeycloakSession session;
    private final SingleUseObjectProvider delegate;
    private final Dispatcher dispatcher;

    /** @param dispatcher {@code null} without a configuration, which records nothing */
    SwitchyardSingleUseObjectProvider(KeycloakSession session, SingleUseObjectProvider delegate, Dispatcher dispatcher) {
        this.session = session;
        this.delegate = delegate;
        this.dispatcher = dispatcher;
    }

    @Override
    public void put(String key, long lifespanSeconds, Map<String, String> notes) {
        delegate.put(key, lifespanSeconds, notes);
        record(() -> CaptureContext.singleUsePut(session, dispatcher, key, lifespanSeconds, notes));
    }

    @Override
    public Map<String, String> get(String key) {
        return delegate.get(key);
    }

    @Override
    public Map<String, String> remove(String key) {
        Map<String, String> removed = delegate.remove(key);
        if (removed != null) {
            record(() -> CaptureContext.singleUseRemove(session, dispatcher, key));
        }
        return removed;
    }

    @Override
    public boolean replace(String key, Map<String, String> notes) {
        boolean replaced = delegate.replace(key, notes);
        if (replaced) {
            record(() -> CaptureContext.singleUseReplace(session, dispatcher, key, notes));
        }
        return replaced;
    }

    @Override
    public boolean putIfAbsent(String key, long lifespanInSeconds) {
        boolean stored = delegate.putIfAbsent(key, lifespanInSeconds);
        if (stored) {
            record(() -> CaptureContext.singleUsePutIfAbsent(session, dispatcher, key, lifespanInSeconds));
        }
        return stored;
    }

    // The write took effect, so a failure to record it must not fail Keycloak's request (C-5).
    private void record(Runnable capture) {
        if (dispatcher == null) {
            return;
        }
        try {
            capture.run();
        } catch (RuntimeException e) {
            LOG.error("Could not record a single-use record; fix the cause and reconcile the affected short-lived record", e);
        }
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
