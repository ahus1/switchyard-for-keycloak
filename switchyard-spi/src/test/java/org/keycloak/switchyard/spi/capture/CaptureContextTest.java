// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.events.Event;
import org.keycloak.events.EventType;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakTransaction;
import org.keycloak.models.KeycloakTransactionManager;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RealmProvider;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.spi.SwitchyardConfig;

/**
 * A batch that prepare already serialized is dropped when the triggering transaction then rolls back (R-SPI-11, R-SPI-13).
 * Keycloak gives no way to roll back a successful login from outside, so this runs the transaction hooks directly.
 */
class CaptureContextTest {

    private final AtomicInteger received = new AtomicInteger();
    private final AtomicReference<byte[]> lastBody = new AtomicReference<>();
    private HttpServer ingestion;
    private Dispatcher dispatcher;

    @BeforeEach
    void start() throws IOException {
        ingestion = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ingestion.createContext("/", exchange -> {
            lastBody.set(exchange.getRequestBody().readAllBytes());
            received.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        ingestion.start();
        dispatcher = new Dispatcher(new SwitchyardConfig(ClusterName.BLUE,
                URI.create("http://127.0.0.1:" + ingestion.getAddress().getPort() + "/ingest"), "secret", Duration.ofSeconds(2)));
    }

    @AfterEach
    void stop() {
        ingestion.stop(0);
    }

    @Test
    void rollbackAfterPrepareDropsTheBatchAndReleasesTheLock() {
        Transaction rolledBack = logout();
        rolledBack.prepare.forEach(KeycloakTransaction::commit);
        rolledBack.afterCompletion.forEach(KeycloakTransaction::rollback);
        assertEquals(0, received.get());
        assertFalse(dispatcher.locks().acquire(Set.of("user-1"), Duration.ZERO).timedOut(), "lock released");
    }

    @Test
    void commitSendsTheBatch() throws IOException {
        Transaction committed = logout();
        committed.prepare.forEach(KeycloakTransaction::commit);
        committed.afterCompletion.forEach(KeycloakTransaction::commit);
        assertEquals(1, received.get());
        SwitchyardBatch batch = new ObjectMapper().readValue(lastBody.get(), SwitchyardBatch.class);
        assertEquals(List.of("user-1"), batch.userIds());
        assertEquals(List.of("session-1"), batch.sessionIds());
    }

    private record Transaction(List<KeycloakTransaction> prepare, List<KeycloakTransaction> afterCompletion) {
    }

    private Transaction logout() {
        Transaction transaction = new Transaction(new ArrayList<>(), new ArrayList<>());
        KeycloakTransactionManager manager = stub(KeycloakTransactionManager.class, (name, args) -> {
            KeycloakTransaction tx = (KeycloakTransaction) args[0];
            tx.begin();
            (name.equals("enlistPrepare") ? transaction.prepare : transaction.afterCompletion).add(tx);
            return null;
        });
        RealmModel realm = stub(RealmModel.class, (name, args) -> name.equals("getName") ? "test" : null);
        RealmProvider realms = stub(RealmProvider.class, (name, args) -> name.equals("getRealm") ? realm : null);
        Map<String, Object> attributes = new HashMap<>();
        KeycloakSession session = stub(KeycloakSession.class, (name, args) -> switch (name) {
            case "getAttribute" -> attributes.get((String) args[0]);
            case "setAttribute" -> attributes.put((String) args[0], args[1]);
            case "getTransactionManager" -> manager;
            case "realms" -> realms;
            default -> throw new UnsupportedOperationException(name);
        });
        Event event = new Event();
        event.setType(EventType.LOGOUT);
        event.setRealmId("realm-1");
        event.setUserId("user-1");
        event.setSessionId("session-1");
        CaptureContext.record(session, dispatcher, event);
        return transaction;
    }

    private interface Handler {
        Object handle(String name, Object[] args);
    }

    private static <T> T stub(Class<T> type, Handler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (proxy, method, args) -> handler.handle(method.getName(), args)));
    }
}
