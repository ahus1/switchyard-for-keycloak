// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import java.util.Comparator;
import java.util.Optional;

import org.jboss.logging.Logger;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.provider.Provider;
import org.keycloak.provider.ProviderFactory;

/**
 * The selection of the delegate of a wrapping provider factory and the check that Keycloak selected the wrapper (D-39).
 */
public final class Wrapping {

    /** Above every factory of the wrapped SPIs; Keycloak's highest is {@code InfinispanUtils.PROVIDER_ORDER}, {@code 1}. */
    public static final int ORDER = 100;

    private static final Logger LOG = Logger.getLogger(Wrapping.class);

    private Wrapping() {
    }

    /**
     * The supported factory of the SPI with the highest order other than the wrapper itself, or empty if there is none.
     */
    public static Optional<ProviderFactory<?>> delegate(KeycloakSessionFactory factory, Class<? extends Provider> spi, ProviderFactory<?> wrapper) {
        return factory.getProviderFactoriesStream(spi)
                .filter(candidate -> candidate != wrapper)
                .<ProviderFactory<?>>map(candidate -> candidate)
                .max(Comparator.comparingInt(ProviderFactory::order));
    }

    /**
     * Chooses the delegate in {@code postInit}, logs the choice, and logs an {@code ERROR} line if Keycloak's default
     * provider for the SPI is not the wrapper, for example because the operator selected another provider by option.
     */
    public static Optional<ProviderFactory<?>> init(KeycloakSessionFactory factory, Class<? extends Provider> spi, ProviderFactory<?> wrapper) {
        Optional<ProviderFactory<?>> delegate = delegate(factory, spi, wrapper);
        if (delegate.isPresent()) {
            LOG.debugf("Wrapping the %s provider '%s'", spi.getSimpleName(), delegate.get().getId());
        } else {
            LOG.errorf("No %s provider to wrap; check that this Keycloak version is supported", spi.getSimpleName());
        }
        ProviderFactory<?> selected = factory.getProviderFactory(spi);
        if (selected != wrapper) {
            LOG.errorf("Keycloak uses the %s provider '%s' instead of '%s', so Switchyard does not see its writes; do not select a provider for this SPI",
                    spi.getSimpleName(), selected == null ? null : selected.getId(), Switchyard.PROVIDER_ID);
        }
        return delegate;
    }
}
