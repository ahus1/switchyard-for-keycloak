// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.UserLogout;

class ShutdownReportTest {

    // R-DLV-9
    @Test
    void reportsEveryOpenBatchWithItsResyncRequest() {
        InMemoryEventStore store = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC());
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        store.store(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, first, ClusterName.BLUE, "realm", 0L,
                List.of("u1"), List.of(), List.of(new UserLogout("u1")), null));
        store.store(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, second, ClusterName.BLUE, "realm", 0L,
                List.of("u2"), List.of("s1"), List.of(new SessionLogout("s1", "u2")), null));
        store.claim(ClusterName.GREEN, 1);

        assertEquals(List.of(
                "Shutdown discarded in-flight batch 1 from BLUE for GREEN: batch " + first + " of realm realm with [USER_LOGOUT u1]; "
                        + "to resync, send {\"users\":[\"u1\"],\"sessions\":[]}",
                "Shutdown discarded queued batch 2 from BLUE for GREEN: batch " + second + " of realm realm with [SESSION_LOGOUT s1 of u2]; "
                        + "to resync, send {\"users\":[],\"sessions\":[{\"id\":\"s1\",\"userId\":\"u2\"}]}"),
                new ShutdownReport(store, new ObjectMapper()).lines());
    }
}
