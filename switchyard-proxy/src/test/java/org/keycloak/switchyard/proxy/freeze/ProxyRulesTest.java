// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.freeze;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.freeze.ProxyRules.Outcome;
import org.keycloak.switchyard.proxy.state.DesiredState;
import org.keycloak.switchyard.proxy.state.InMemoryStateStore;
import org.keycloak.switchyard.proxy.state.ProxySnapshot;
import org.keycloak.switchyard.proxy.state.StateStore;

// R-CFG-12, R-CFG-13, R-CFG-20, R-STA-21, D-313
class ProxyRulesTest {

    private static final String ONE = "rules:\n  - path: /realms/{realm}/one/{x}\n    category: frozen\n    message: one\n";
    private static final String TWO = "rules:\n  - path: /realms/{realm}/two/{x}\n    category: frozen\n    message: two\n";

    private static String hash(String text) {
        return WriteRules.parse(text.getBytes(StandardCharsets.UTF_8), false).sha256();
    }

    private static ProxySnapshot snapshot(long version, String text, boolean mismatch) {
        return new ProxySnapshot(version, "1", Mode.BLUE, false, CaptureState.RECORDING, true, text == null ? null : hash(text), text, mismatch, null);
    }

    @Test
    void startsWithoutRulesAndReplacesThemAsAWhole() {
        ProxyRules rules = new ProxyRules();
        assertTrue(rules.rules().isEmpty());
        assertEquals(Outcome.REPLACED, rules.install(1, hash(ONE), ONE));
        assertEquals(hash(ONE), rules.hash().orElseThrow());
        WriteRules first = rules.rules().orElseThrow();
        assertEquals(Outcome.REPLACED, rules.install(2, hash(TWO), TWO));
        assertEquals(hash(TWO), rules.hash().orElseThrow());
        assertEquals(1, rules.rules().orElseThrow().rules().size());
        assertEquals("one", first.rules().get(0).response().message(), "a reader of the old rules is not affected");
        assertEquals(Outcome.REPLACED, rules.install(3, null, null));
        assertTrue(rules.rules().isEmpty());
    }

    @Test
    void anOlderVersionOrAnUnchangedHashReplacesNothing() {
        ProxyRules rules = new ProxyRules();
        AtomicInteger replacements = new AtomicInteger();
        rules.onReplaced(replacements::incrementAndGet);
        rules.install(5, hash(ONE), ONE);
        WriteRules installed = rules.rules().orElseThrow();

        assertEquals(Outcome.STALE, rules.install(4, hash(TWO), TWO), "a delayed update");
        assertEquals(Outcome.UNCHANGED, rules.install(6, hash(ONE), ONE));
        assertSame(installed, rules.rules().orElseThrow());
        assertEquals(6, rules.version());
        assertEquals(1, replacements.get(), "the warnings restart only when the rules change");
    }

    @Test
    void invalidRulesAndAMismatchedHashKeepTheInstalledRules() {
        ProxyRules rules = new ProxyRules();
        rules.install(1, hash(ONE), ONE);
        assertEquals(Outcome.REJECTED, rules.install(2, hash(TWO), "rules: ["));
        assertEquals(Outcome.REJECTED, rules.install(3, hash(TWO), ONE.replace("one", "other")));
        assertEquals(Outcome.REJECTED, rules.install(4, hash(TWO), null));
        assertEquals(hash(ONE), rules.hash().orElseThrow());
        assertEquals(1, rules.version());
    }

    @Test
    void aSnapshotInstallsItsRulesAndAControllerOfAnotherVersionHasNone() {
        ProxySnapshot parsed = ProxyRules.prepare(snapshot(1, ONE, false));
        assertEquals(hash(ONE), ((WriteRules) parsed.installedRules()).sha256());
        assertTrue(ProxyRules.prepare(snapshot(2, null, true)).installedRules() == null);
    }

    @Test
    void anIsolatedProxyRetainsItsRulesUntilTheControllerSendsNewOnes(@TempDir Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("rules.yaml"), ONE);
        RulesFile controller = new RulesFile(Optional.of(file.toString()));
        ProxyRules proxy = new ProxyRules();
        RulesFile.Loaded loaded = controller.current().orElseThrow();
        DesiredState desired = new DesiredState(loaded.generation(), "1", Mode.BLUE, false, CaptureState.SLEEPING, false, null, null, null)
                .withRules(loaded.sha256(), loaded.text());
        proxy.install(desired.version(), desired.rulesHash(), loaded.text());

        Files.writeString(file, TWO);
        controller.reload();
        assertEquals(hash(ONE), proxy.hash().orElseThrow(), "a reload has not reached the isolated proxy");

        Files.writeString(file, "rules: [");
        assertTrue(org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, controller::reload).getMessage() != null);
        assertEquals(hash(TWO), controller.current().orElseThrow().sha256(), "an invalid reload keeps the controller's rules");
        assertEquals(2, controller.current().orElseThrow().generation());

        RulesFile.Loaded latest = controller.current().orElseThrow();
        assertEquals(Outcome.REPLACED, proxy.install(latest.generation(), latest.sha256(), latest.text()));
        assertEquals(hash(TWO), proxy.hash().orElseThrow());
    }

    @Test
    void theDesiredStateCarriesTheRulesWithTheirHashOrNeither() {
        DesiredState plain = new DesiredState(1, "1", Mode.BLUE, false, null, false, null, null, null);
        assertEquals(hash(ONE), plain.withRules(hash(ONE), ONE).rulesHash());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> plain.withRules(hash(ONE), null));
    }

    @Test
    void reloadPersistsTheSharedVersionBeforePublishingAndKeepsBothOnFailure(@TempDir Path dir) throws Exception {
        Path path = Files.writeString(dir.resolve("rules.yaml"), ONE);
        RulesFile file = new RulesFile(Optional.of(path.toString()));
        StateStore backing = new InMemoryStateStore(Mode.BLUE, Clock.systemUTC());
        AtomicBoolean fail = new AtomicBoolean();
        StateStore store = (StateStore) java.lang.reflect.Proxy.newProxyInstance(StateStore.class.getClassLoader(), new Class<?>[] { StateStore.class },
                (proxy, method, args) -> {
                    if (method.getName().equals("compareAndSetController") && fail.get()) {
                        throw new StateStore.StateWriteException("failed", null);
                    }
                    try {
                        return method.invoke(backing, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        RulesDistribution distribution = new RulesDistribution(file, store);
        java.util.function.Function<StateStore.State, DesiredState> build = s ->
                new DesiredState(s.controller().desiredVersion(), "1", s.mode(), false, CaptureState.SLEEPING, false, null, null, null);
        DesiredState first = distribution.desired(build);
        assertEquals(1, first.version());
        assertEquals(hash(ONE), first.rulesHash());

        Files.writeString(path, TWO);
        fail.set(true);
        org.junit.jupiter.api.Assertions.assertThrows(StateStore.StateWriteException.class, distribution::reload);
        assertEquals(first, distribution.desired(build));

        fail.set(false);
        distribution.reload();
        DesiredState second = distribution.desired(build);
        assertEquals(2, second.version());
        assertEquals(hash(TWO), second.rulesHash());

        Files.writeString(path, "rules: [");
        org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, distribution::reload);
        assertEquals(second, distribution.desired(build));

        Files.writeString(path, TWO);
        distribution.reload();
        assertEquals(3, distribution.desired(build).version(), "even an unchanged valid reload is published");
    }

}
