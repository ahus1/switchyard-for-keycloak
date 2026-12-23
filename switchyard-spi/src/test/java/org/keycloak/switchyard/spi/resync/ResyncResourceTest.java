// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.resync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collection;
import java.util.Optional;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.Test;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.spi.SwitchyardConfig;
import org.keycloak.switchyard.spi.capture.CaptureStates;
import org.keycloak.switchyard.spi.capture.Dispatcher;
import org.keycloak.switchyard.spi.capture.Guard;
import org.keycloak.switchyard.spi.capture.Resync;

class ResyncResourceTest {

    private static final byte[] FLAGGED = "{\"users\":[\"u1\"],\"sessions\":[{\"id\":\"s1\",\"userId\":\"u2\"}],\"outbox\":true}".getBytes(StandardCharsets.UTF_8);
    private static final byte[] UNFLAGGED = "{\"users\":[\"u1\"],\"sessions\":[{\"id\":\"s1\",\"userId\":\"u2\"}]}".getBytes(StandardCharsets.UTF_8);

    // R-RSY-11 is withdrawn: the flag the controller set for an outbox write is ignored, and the resync is sent
    @Test
    void anOutboxFlagIsIgnoredAndTheResyncSent() {
        Resync.Outcome flagged = ResyncResource.outcome(null, realm(), Optional.of(dispatcher()), 100, FLAGGED, true);

        assertEquals(503, flagged.status());
        assertTrue(flagged.body().contains("\"locked\""), flagged.body());
        assertEquals(flagged, ResyncResource.outcome(null, realm(), Optional.of(dispatcher()), 100, UNFLAGGED, true));
    }

    // a guard whose lock always times out, so a send answers as today's resync does without touching the database
    private static Dispatcher dispatcher() {
        Guard timedOut = new Guard() {
            @Override
            public boolean run(KeycloakSession origin, String realmId, Collection<String> users, Collection<String> sessions, long deadlineNanos,
                    Work work) {
                return false;
            }
        };
        Dispatcher dispatcher = new Dispatcher(new SwitchyardConfig(ClusterName.BLUE, URI.create("http://127.0.0.1:9"), "a-shared-secret-of-at-least-32-bytes",
                Duration.ofMillis(100), SwitchyardConfig.DEFAULT_RESYNC_MAX_ENTRIES, SwitchyardConfig.DEFAULT_CAPTURE_REFRESH_INTERVAL,
                new SecretKeySpec(new byte[32], "AES"), Duration.ofSeconds(5), Duration.ofHours(1)), timedOut);
        CaptureStates.recording(dispatcher);
        return dispatcher;
    }

    private static RealmModel realm() {
        return (RealmModel) Proxy.newProxyInstance(RealmModel.class.getClassLoader(), new Class<?>[] {RealmModel.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getId" -> "realm-id";
                    case "getName" -> "realm";
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }
}
