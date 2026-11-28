// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.freeze;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import io.quarkus.runtime.Startup;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;

/** The operator's rules file, read when the proxy starts and replaceable by a reload; an invalid file stops the start (R-CFG-12, R-CFG-13). */
@Startup
@ApplicationScoped
public class OperatorRules {

    private static final Logger LOG = Logger.getLogger(OperatorRules.class);

    private final AtomicReference<Optional<WriteRules>> rules;
    private final Optional<String> file;
    private volatile Instant loadedAt;

    /** The rules a reload added, removed and changed, by name, and whether the file's hash differs from the rules before. */
    public record Reload(String file, String sha256, boolean hashChanged, List<String> added, List<String> removed, List<String> changed) {
    }

    /** The option of the rules file is not set, so there is nothing to reload. */
    public static final class NotSetException extends RuntimeException {
        NotSetException() {
            super("switchyard.rules-file is not set");
        }
    }

    public OperatorRules(SwitchyardConfig config) {
        this.file = config.rulesFile();
        this.rules = new AtomicReference<>(load(file));
        this.loadedAt = file.isPresent() ? Instant.now() : null;
    }

    /** The operator's rules, or none when the option is not set. */
    public Optional<WriteRules> rules() {
        return rules.get();
    }

    /** The path of the rules file, or none when the option is not set. */
    public Optional<String> path() {
        return file;
    }

    /** When the rules in use were loaded, at start or by the last valid reload; {@code null} without a rules file. */
    public Instant loadedAt() {
        return loadedAt;
    }

    /** The SHA-256 hash of the rules file in use, or none when the option is not set. */
    public Optional<String> hash() {
        return rules.get().map(WriteRules::sha256);
    }

    /** Makes the rules the ones that {@link WriteGate} classifies with from the next request on. */
    void replace(WriteRules next) {
        rules.set(Optional.of(next));
        loadedAt = Instant.now();
    }

    /**
     * Reads the file again and uses it only if it is valid (R-CFG-13); the rules in use stay otherwise.
     *
     * @throws NotSetException if the option is not set
     * @throws WriteRules.InvalidRulesException or another {@link RuntimeException} naming the rule and the error, if the file is invalid or unreadable
     */
    public synchronized Reload reload() {
        if (file.isEmpty()) {
            throw new NotSetException();
        }
        WriteRules next = WriteRules.read(Path.of(file.get()));
        Optional<WriteRules> previous = rules.get();
        Map<String, WriteRules.Rule> before = new HashMap<>();
        previous.ifPresent(r -> r.rules().forEach(rule -> before.put(rule.name(), rule)));
        List<String> added = new ArrayList<>();
        List<String> changed = new ArrayList<>();
        Map<String, WriteRules.Rule> after = new HashMap<>();
        for (WriteRules.Rule rule : next.rules()) {
            after.put(rule.name(), rule);
            WriteRules.Rule old = before.get(rule.name());
            if (old == null) {
                added.add(rule.name());
            } else if (!old.equals(rule)) {
                changed.add(rule.name());
            }
        }
        List<String> removed = before.keySet().stream().filter(name -> !after.containsKey(name)).sorted().toList();
        boolean hashChanged = previous.isEmpty() || !previous.get().sha256().equals(next.sha256());
        replace(next);
        return new Reload(file.get(), next.sha256(), hashChanged, added, removed, changed);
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
