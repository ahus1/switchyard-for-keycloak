// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import io.quarkus.runtime.Startup;
import jakarta.enterprise.context.ApplicationScoped;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.jboss.logging.Logger;

/** The operator's rules file, read when the proxy starts and replaceable by a reload; an invalid file stops the start (R-CFG-12, R-CFG-13). */
@Startup
@ApplicationScoped
public class OperatorRules {

    private static final Logger LOG = Logger.getLogger(OperatorRules.class);

    private final AtomicReference<Optional<WriteRules>> rules;

    public OperatorRules(SwitchyardConfig config) {
        this.rules = new AtomicReference<>(load(config.rulesFile()));
    }

    /** The operator's rules, or none when the option is not set. */
    public Optional<WriteRules> rules() {
        return rules.get();
    }

    /** Makes the rules the ones that {@link WriteGate} classifies with from the next request on. */
    void replace(WriteRules next) {
        rules.set(Optional.of(next));
    }

    static Optional<WriteRules> load(Optional<String> file) {
        if (file.isEmpty()) {
            return Optional.empty();
        }
        try {
            WriteRules loaded = WriteRules.read(Path.of(file.get()));
            LOG.infof("Using the rules file %s with %d rules, SHA-256 %s", file.get(), loaded.rules().size(), loaded.sha256());
            return Optional.of(loaded);
        } catch (RuntimeException e) {
            LOG.errorf("The proxy refuses to start with the rules file %s: %s", file.get(), e.getMessage());
            throw new IllegalStateException("Invalid rules file " + file.get() + ": " + e.getMessage(), e);
        }
    }
}
