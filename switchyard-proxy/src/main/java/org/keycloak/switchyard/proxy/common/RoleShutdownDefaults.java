// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

import io.smallrye.config.ConfigSourceContext;
import io.smallrye.config.ConfigSourceFactory;
import io.smallrye.config.ConfigValue;
import io.smallrye.config.PropertiesConfigSource;
import org.eclipse.microprofile.config.spi.ConfigSource;

/**
 * Supplies the Quarkus shutdown delay and timeout that fit the process's role, below every other source, so an operator's setting of either wins on its own (R-PRX-145, R-PRX-50, D-354).
 * The controller leaves quickly, as nobody balances traffic to it; the proxy keeps serving for the delay and then drains within Kubernetes' default grace period.
 * A missing or invalid role gets no defaults, since the role's own validation refuses the start.
 */
public class RoleShutdownDefaults implements ConfigSourceFactory {

    static final String NAME = "Switchyard role shutdown defaults";
    static final String ROLE = "switchyard.role";
    static final String DELAY = "quarkus.shutdown.delay";
    static final String TIMEOUT = "quarkus.shutdown.timeout";

    @Override
    public Iterable<ConfigSource> getConfigSources(ConfigSourceContext context) {
        ConfigValue role = context.getValue(ROLE);
        return defaults(role == null ? null : role.getValue()).<Iterable<ConfigSource>>map(values -> List.of(new PropertiesConfigSource(values, NAME, 1))).orElse(List.of());
    }

    @Override
    public OptionalInt getPriority() {
        return OptionalInt.of(1);
    }

    static Optional<Map<String, String>> defaults(String role) {
        if (role == null) {
            return Optional.empty();
        }
        return switch (role.trim().toUpperCase(Locale.ROOT)) {
            case "CONTROLLER" -> Optional.of(Map.of(DELAY, "1s", TIMEOUT, "5s"));
            case "PROXY" -> Optional.of(Map.of(DELAY, "5s", TIMEOUT, "20s"));
            default -> Optional.empty();
        };
    }
}
