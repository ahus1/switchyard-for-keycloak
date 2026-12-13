// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.freeze;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import org.jboss.logging.Logger;
import org.keycloak.switchyard.proxy.state.ProxySnapshot;

/**
 * Validates rules carried in a desired-state snapshot.
 * Until the roles are split, its local installation also supplies the existing monolithic {@link WriteGate}.
 */
public class ProxyRules {

    private static final Logger LOG = Logger.getLogger(ProxyRules.class);

    /** What is installed; {@code rules} is {@code null} without custom rules. */
    public record Installed(long version, WriteRules rules, Instant installedAt) {
    }

    /** What an installation did. */
    public enum Outcome {
        /** The rules differ from the ones before and are in use. */
        REPLACED,
        /** The rules are the ones in use; only the version moved. */
        UNCHANGED,
        /** The version is older than the installed one. */
        STALE,
        /** The payload is invalid or does not match its hash; the installed rules stay. */
        REJECTED
    }

    private final AtomicReference<Installed> installed = new AtomicReference<>(new Installed(-1, null, null));
    private final CopyOnWriteArrayList<Runnable> replaced = new CopyOnWriteArrayList<>();

    /** Calls the listener after each replacement that changes the rules, such as to restart the warnings of {@link WriteGate} (R-CFG-13). */
    public void onReplaced(Runnable listener) {
        replaced.add(listener);
    }

    public Installed installed() {
        return installed.get();
    }

    /** The installed custom rules, or none. */
    public Optional<WriteRules> rules() {
        return Optional.ofNullable(installed.get().rules());
    }

    /** The hash of the installed rules, which the proxy reports as applied, or none. */
    public Optional<String> hash() {
        return rules().map(WriteRules::sha256);
    }

    /** The version of the last installation, or -1 before any. */
    public long version() {
        return installed.get().version();
    }

    /** Validates a full state update before the client publishes and acknowledges it. */
    public static ProxySnapshot prepare(ProxySnapshot snapshot) {
        String hash = snapshot.rulesHash();
        String text = snapshot.rules();
        if (hash == null && text == null) {
            return snapshot.withInstalledRules(null);
        }
        if (hash == null || text == null) {
            throw new IllegalArgumentException("the rules and their hash are set together");
        }
        WriteRules parsed = WriteRules.parse(text.getBytes(StandardCharsets.UTF_8), false);
        if (!parsed.sha256().equals(hash)) {
            throw new IllegalArgumentException("the rules do not match their hash");
        }
        return snapshot.withInstalledRules(parsed);
    }

    /** Resets warning throttles for a newly applied reload, including one whose content did not change. */
    public static void resetForReload(ProxySnapshot previous, ProxySnapshot next, Runnable reset) {
        if (previous != null && (previous.rulesRevision() != next.rulesRevision()
                || !java.util.Objects.equals(previous.rulesHash(), next.rulesHash()))) {
            reset.run();
        }
    }

    /** Installs the rules of {@code version}, whose text must hash to {@code hash}; both are {@code null} for no custom rules. */
    public synchronized Outcome install(long version, String hash, String text) {
        Installed before = installed.get();
        if (version < before.version()) {
            return Outcome.STALE;
        }
        String beforeHash = before.rules() == null ? null : before.rules().sha256();
        WriteRules next = null;
        if (hash != null || text != null) {
            try {
                if (hash == null || text == null) {
                    throw new IllegalArgumentException("the rules and their hash are set together");
                }
                next = WriteRules.parse(text.getBytes(StandardCharsets.UTF_8), false);
                if (!next.sha256().equals(hash)) {
                    throw new IllegalArgumentException("the rules do not match their hash " + hash);
                }
            } catch (RuntimeException e) {
                LOG.errorf("The proxy keeps its installed rules, as version %d of the desired state has invalid rules (%s); correct the rules file of the controller and reload it",
                        version, e.getClass().getSimpleName());
                return Outcome.REJECTED;
            }
        }
        if (java.util.Objects.equals(beforeHash, hash)) {
            installed.set(new Installed(version, before.rules(), before.installedAt()));
            return Outcome.UNCHANGED;
        }
        installed.set(new Installed(version, next, Instant.now()));
        replaced.forEach(Runnable::run);
        return Outcome.REPLACED;
    }

    synchronized void install(long version, WriteRules rules) {
        Installed before = installed.get();
        if (version < before.version()) {
            throw new IllegalStateException("the local rules generation moved backwards");
        }
        String oldHash = before.rules() == null ? null : before.rules().sha256();
        if (java.util.Objects.equals(oldHash, rules.sha256())) {
            installed.set(new Installed(version, before.rules(), before.installedAt()));
        } else {
            installed.set(new Installed(version, rules, Instant.now()));
            replaced.forEach(Runnable::run);
        }
    }
}
