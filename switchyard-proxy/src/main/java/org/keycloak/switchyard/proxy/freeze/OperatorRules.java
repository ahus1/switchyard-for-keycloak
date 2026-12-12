// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.freeze;

import java.time.Instant;
import java.util.Optional;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * The rules that {@link WriteGate} and the status read: the installed rules of {@link ProxyRules}, fed from the controller's {@link RulesFile}.
 * A reload goes through the {@link RulesDistribution}, which advances the desired-state version that proxies apply.
 */
@ApplicationScoped
public class OperatorRules {

    private final RulesFile file;
    private final RulesDistribution distribution;
    private final ProxyRules installed = new ProxyRules();

    public OperatorRules(RulesFile file) {
        this(file, null);
    }

    @Inject
    public OperatorRules(RulesFile file, RulesDistribution distribution) {
        this.file = file;
        this.distribution = distribution;
        file.current().ifPresent(this::install);
    }

    /** The operator's rules, or none when the option is not set. */
    public Optional<WriteRules> rules() {
        return installed.rules();
    }

    /** The installed rules and the proxy-side replacement. */
    public ProxyRules installed() {
        return installed;
    }

    /** The path of the rules file, or none when the option is not set. */
    public Optional<String> path() {
        return file.path();
    }

    /** When the rules in use were installed, at start or by the last valid reload; {@code null} without a rules file. */
    public Instant loadedAt() {
        return file.current().map(RulesFile.Loaded::loadedAt).orElse(null);
    }

    /** The SHA-256 hash of the rules file in use, or none when the option is not set. */
    public Optional<String> hash() {
        return installed.hash();
    }

    /** Reads the file again and installs it only if it is valid (R-CFG-13); the rules in use stay otherwise. */
    public synchronized RulesFile.Reload reload() {
        RulesFile.Reload reload = distribution != null ? distribution.reload() : file.reload();
        install(file.current().orElseThrow());
        return reload;
    }

    private void install(RulesFile.Loaded loaded) {
        installed.install(loaded.generation(), loaded.rules());
    }
}
