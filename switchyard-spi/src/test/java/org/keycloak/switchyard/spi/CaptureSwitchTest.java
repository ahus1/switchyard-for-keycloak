// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.keycloak.cluster.ClusterProvider;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.cache.infinispan.ClearCacheEvent;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureReport;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.spi.capture.CaptureSwitch;
import org.keycloak.switchyard.spi.capture.Dispatcher;

/**
 * The stored state the node acts on, the default without one, the options, and the gate that keeps a sleeping node from capturing
 * (R-CAP-1 … R-CAP-5, R-SPI-92, R-CFG-7, D-75).
 */
class CaptureSwitchTest {

    private static final Map<String, String> REQUIRED = Map.of("cluster", "blue", "controller-url", "https://controller:8080",
            "secret", "a-shared-secret-of-at-least-32-bytes", "encryption-key", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=");

    private static final String EPOCH = "11111111-1111-1111-1111-111111111111";

    private final List<String> notified = new ArrayList<>();

    @Test
    void refreshIntervalDefaultsToAMinute() {
        SwitchyardConfig config = SwitchyardConfig.read(REQUIRED::get).orElseThrow();
        assertEquals(Duration.ofSeconds(60), config.captureRefreshInterval());
        assertEquals(Duration.ofSeconds(5), config(Map.of("capture-refresh-interval", "5s")).captureRefreshInterval());
        assertThrows(IllegalArgumentException.class, () -> config(Map.of("capture-refresh-interval", "0s")));
    }

    @Test
    void withoutAStoredStateTheNodeSleeps() {
        CaptureSwitch capture = dispatcher().capture();
        capture.read(session(null));
        assertFalse(capture.recording(), "a new installation sleeps until an operator wakes it");
        CaptureReport report = capture.report();
        assertEquals(ClusterName.BLUE, report.cluster());
        assertEquals(CaptureState.SLEEPING, report.record().state());
        assertEquals(CaptureRoute.PROXY, report.record().route());
        assertFalse(report.stored());
        assertNull(report.record().storedAt());
        assertNull(report.ageMillis());
        assertEquals(60_000, report.refreshIntervalMillis());
    }

    @Test
    void decidedStateIsActedOnAndNotifiesTheCluster() {
        CaptureSwitch capture = dispatcher().capture();
        capture.decided(session(null), recording(CaptureRoute.PROXY));
        assertTrue(capture.recording());
        assertTrue(capture.report().stored());
        assertEquals(EPOCH, capture.view().recordingEpoch());
        assertEquals(List.of(CaptureSwitch.TASK_KEY), notified);
    }

    @Test
    void readKeepsTheStateIfItCannotBeRead() {
        CaptureSwitch capture = dispatcher().capture();
        capture.decided(session(null), recording(CaptureRoute.PROXY));
        capture.read(failing());
        assertTrue(capture.recording(), "a failed read keeps the previous state");
    }

    /** R-CAP-30: a committed sleeping state keeps its generation and destination in the report. */
    @Test
    void sleepingStateKeepsItsGeneration() {
        CaptureSwitch capture = dispatcher().capture();
        capture.decided(session(null), recording(CaptureRoute.PROXY));
        capture.decided(session(null), new CaptureRecord(CaptureState.SLEEPING, 2L, CaptureRoute.PROXY, 2L, ClusterName.BLUE, null, null));
        assertFalse(capture.recording());
        assertTrue(capture.report().stored());
        assertEquals(2L, capture.report().record().generation());
    }

    @Test
    void localCaptureReportDoesNotCacheOutboxCounts() {
        CaptureSwitch capture = dispatcher().capture();
        assertNull(capture.report().outbox(), "the current outbox count is read for the capture request");
    }

    @Test
    void routeChangeIsAppliedEvenWhenTheStateStaysRecording() {
        CaptureSwitch capture = dispatcher().capture();
        capture.decided(session(null), recording(CaptureRoute.PROXY));
        List<CaptureRoute> changes = new ArrayList<>();
        capture.onChange(() -> changes.add(capture.route()));

        capture.decided(session(null), recording(CaptureRoute.DIRECT));

        assertEquals(CaptureRoute.DIRECT, capture.route());
        assertEquals(List.of(CaptureRoute.DIRECT), changes);
    }

    private static SwitchyardConfig config(Map<String, String> options) {
        Map<String, String> all = new HashMap<>(REQUIRED);
        all.putAll(options);
        return SwitchyardConfig.read(all::get).orElseThrow();
    }

    private static CaptureRecord recording(CaptureRoute route) {
        return new CaptureRecord(CaptureState.RECORDING, 1L, route, 1L, ClusterName.BLUE, EPOCH, null);
    }

    // a session whose database holds no stored state
    private KeycloakSession session(Object entity) {
        EntityManager em = stub(EntityManager.class, Map.of("find", args -> entity));
        JpaConnectionProvider jpa = stub(JpaConnectionProvider.class, Map.of("getEntityManager", args -> em));
        ClusterProvider cluster = stub(ClusterProvider.class, Map.of("notify", args -> {
            assertEquals(ClearCacheEvent.getInstance(), args[1]);
            assertEquals(true, args[2], "the deciding node acts on the state itself");
            return notified.add((String) args[0]);
        }));
        return stub(KeycloakSession.class, Map.of("getProvider",
                args -> args[0] == JpaConnectionProvider.class ? jpa : args[0] == ClusterProvider.class ? cluster : null));
    }

    private KeycloakSession failing() {
        JpaConnectionProvider jpa = stub(JpaConnectionProvider.class, Map.of());
        return stub(KeycloakSession.class, Map.of("getProvider", args -> jpa));
    }

    private interface Handler {
        Object handle(Object[] args);
    }

    private static <T> T stub(Class<T> type, Map<String, Handler> handlers) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
            Handler handler = handlers.get(method.getName());
            if (handler == null) {
                throw new UnsupportedOperationException(type.getSimpleName() + "." + method.getName());
            }
            Object result = handler.handle(args);
            return method.getReturnType() == void.class ? null : result;
        }));
    }

    private static Dispatcher dispatcher() {
        return new Dispatcher(SwitchyardConfig.read(REQUIRED::get).orElseThrow());
    }
}
