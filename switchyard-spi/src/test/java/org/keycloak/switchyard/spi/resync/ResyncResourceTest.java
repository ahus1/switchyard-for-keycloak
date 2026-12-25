// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.resync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.Test;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.ResyncRequest;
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

    // R-RSY-1, R-RSY-4, D-383: the administrator's resync records its entries and answers with their number; a refused request records nothing
    @Test
    void anAdministratorsResyncAnswersWithTheNumberItRecordedAndARefusalRecordsNothing() {
        List<ResyncRequest> recorded = new ArrayList<>();
        ResyncResource.Recording recording = request -> {
            recorded.add(request);
            return 3;
        };

        Resync.Outcome outcome = ResyncResource.outcome(null, realm(), Optional.of(dispatcher()), 100, UNFLAGGED, false, recording);

        assertEquals(202, outcome.status());
        assertEquals("{\"recorded\":3}", outcome.body());
        assertEquals(List.of("u1"), recorded.getFirst().users());

        byte[] tooMany = ("{\"users\":[" + IntStream.range(0, 101).mapToObj(i -> "\"u" + i + "\"").collect(Collectors.joining(",")) + "]}")
                .getBytes(StandardCharsets.UTF_8);
        assertEquals(400, ResyncResource.outcome(null, realm(), Optional.of(dispatcher()), 100, tooMany, false, recording).status());
        assertEquals(400, ResyncResource.outcome(null, realm(), Optional.of(dispatcher()), 100, "{\"users\":[]}".getBytes(StandardCharsets.UTF_8), false,
                recording).status());
        Dispatcher sleeping = dispatcher();
        CaptureStates.sleeping(sleeping);
        Resync.Outcome refused = ResyncResource.outcome(null, realm(), Optional.of(sleeping), 100, UNFLAGGED, false, recording);
        assertEquals(409, refused.status());
        assertTrue(refused.body().contains("\"sleeping\""), refused.body());
        assertEquals(503, ResyncResource.outcome(null, realm(), Optional.empty(), 100, UNFLAGGED, false, recording).status());
        assertEquals(1, recorded.size(), "only the accepted request records");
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
