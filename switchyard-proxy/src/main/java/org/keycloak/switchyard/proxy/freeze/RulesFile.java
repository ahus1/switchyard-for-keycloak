// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.freeze;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import io.quarkus.runtime.Startup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;

/**
 * The controller's side of the operator's rules file: it reads and validates the file when the process starts and on each reload, and offers the validated rules for the desired state (R-CFG-12, R-CFG-13, D-313).
 * An invalid file stops the start, and an invalid reload keeps the rules before it.
 * What a proxy applies is {@link ProxyRules}, never this file.
 */
@Startup
@ApplicationScoped
public class RulesFile {

    private static final Logger LOG = Logger.getLogger(RulesFile.class);

    private final Optional<String> file;
    private volatile Loaded current;

    /**
     * The validated file.
     *
     * @param generation counts the loads that changed the file's hash; the desired-state version is allocated separately
     * @param content    the bytes the hash covers, which a proxy validates again
     */
    public record Loaded(long generation, WriteRules rules, byte[] content, Instant loadedAt) {

        public Loaded {
            content = content.clone();
        }

        @Override
        public byte[] content() {
            return content.clone();
        }

        public String sha256() {
            return rules.sha256();
        }

        /** The rules as the text that travels in the desired state. */
        public String text() {
            return new String(content, StandardCharsets.UTF_8);
        }

    }

    /** The rules a reload added, removed and changed, by name, and whether the file's hash differs from the rules before. */
    public record Reload(String file, String sha256, boolean hashChanged, long generation, List<String> added, List<String> removed, List<String> changed) {
    }

    /** The option of the rules file is not set, so there is nothing to reload. */
    public static final class NotSetException extends RuntimeException {
        NotSetException() {
            super("switchyard.rules-file is not set");
        }
    }

    @Inject
    public RulesFile(SwitchyardConfig config) {
        this(config.rulesFile());
    }

    RulesFile(Optional<String> file) {
        this.file = file;
        this.current = load(file);
    }

    /** The path of the rules file, or none when the option is not set. */
    public Optional<String> path() {
        return file;
    }

    /** The rules in use, or none when the option is not set. */
    public Optional<Loaded> current() {
        return Optional.ofNullable(current);
    }

    /**
     * Reads the file again and uses it only if it is valid (R-CFG-13); the rules in use stay otherwise.
     *
     * @throws NotSetException if the option is not set
     * @throws WriteRules.InvalidRulesException or another {@link RuntimeException} naming the rule and the error, if the file is invalid or unreadable
     */
    public synchronized Reload reload() {
        Prepared prepared = prepareReload();
        publish(prepared);
        return prepared.reload();
    }

    record Prepared(Loaded loaded, Reload reload) {
    }

    synchronized Prepared prepareReload() {
        if (file.isEmpty()) {
            throw new NotSetException();
        }
        byte[] content = WriteRules.readContent(Path.of(file.get()));
        WriteRules next = WriteRules.parse(content, false);
        Loaded previous = current;
        Map<String, WriteRules.Rule> before = new HashMap<>();
        if (previous != null) {
            previous.rules().rules().forEach(rule -> before.put(rule.name(), rule));
        }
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
        boolean hashChanged = previous == null || !previous.sha256().equals(next.sha256());
        long generation = previous == null ? 1 : previous.generation() + (hashChanged ? 1 : 0);
        Loaded loaded = new Loaded(generation, next, content, Instant.now());
        return new Prepared(loaded, new Reload(file.get(), next.sha256(), hashChanged, generation, added, removed, changed));
    }

    synchronized void publish(Prepared prepared) {
        current = prepared.loaded();
    }

    static Loaded load(Optional<String> file) {
        if (file.isEmpty()) {
            return null;
        }
        try {
            byte[] content = WriteRules.readContent(Path.of(file.get()));
            WriteRules loaded = WriteRules.parse(content, false);
            LOG.infof("Using the rules file %s with %d rules, SHA-256 %s", file.get(), loaded.rules().size(), loaded.sha256());
            return new Loaded(1, loaded, content, Instant.now());
        } catch (RuntimeException e) {
            LOG.errorf("The controller refuses to start with the rules file %s: %s", file.get(), e.getMessage());
            throw new IllegalStateException("Invalid rules file " + file.get() + ": " + e.getMessage(), e);
        }
    }
}
