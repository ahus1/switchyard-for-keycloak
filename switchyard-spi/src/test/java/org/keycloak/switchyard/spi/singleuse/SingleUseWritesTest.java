// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.singleuse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.keycloak.models.KeycloakContext;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakTransactionManager;
import org.keycloak.models.RealmModel;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.common.SingleUseRemove;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.TokenRevoke;

class SingleUseWritesTest {

    private final List<SwitchyardPayload> recorded = new ArrayList<>();
    private final SingleUseWrites.Sink sink = (session, realmId, payload) -> {
        assertEquals("realm-1", realmId);
        recorded.add(payload);
    };

    // R-SPI-34, R-SPI-41, A-30, D-40, D-51
    @Test
    void recordsTheWritesThatReplicateWithTheirWireKeysAndExpiries() {
        KeycloakSession session = session(true);
        long before = System.currentTimeMillis();

        SingleUseWrites.put(session, sink, "par:realm-1:a", 60, Map.of("x", "1"));
        SingleUseWrites.replace(session, sink, "dev:c", Map.of("y", "1"));
        SingleUseWrites.remove(session, sink, "rm:d");
        SingleUseWrites.put(session, sink, "code:e", 30, Map.of("z", "1"));
        SingleUseWrites.remove(session, sink, "refreshLock:f");
        SingleUseWrites.putIfAbsent(session, sink, "token-g.revoked", 30);
        SingleUseWrites.revoke(session, sink, "token-h", 40);
        SingleUseWrites.remove(session, sink, "token-h.revoked");
        SingleUseWrites.replace(session, sink, "token-h.revoked", Map.of());

        assertEquals(5, recorded.size(), "codes, refresh locks and changes to a revocation are not recorded");
        SingleUsePut par = (SingleUsePut) recorded.get(0);
        assertEquals("par:a", par.key(), "the wire leaves out the realm ID of a pushed authorization request");
        assertEquals(Map.of("x", "1"), par.notes());
        assertTrue(par.expiresAt() >= before + 60_000 && par.expiresAt() <= System.currentTimeMillis() + 60_000);
        assertEquals(new SingleUsePut("dev:c", null, Map.of("y", "1")), recorded.get(1), "a replace keeps the lifespan");
        assertEquals(new SingleUseRemove("rm:d"), recorded.get(2));
        TokenRevoke g = (TokenRevoke) recorded.get(3);
        assertEquals("token-g", g.tokenId());
        assertTrue(g.expiresAt() >= before + 30_000);
        assertEquals("token-h", ((TokenRevoke) recorded.get(4)).tokenId());
    }

    @Test
    void recordsNothingOutsideATransaction() {
        SingleUseWrites.put(session(false), sink, "dev:a", 30, null);
        SingleUseWrites.revoke(session(false), sink, "token", 30);

        assertEquals(List.of(), recorded);
    }

    private static KeycloakSession session(boolean active) {
        RealmModel realm = proxy(RealmModel.class, (method, args) -> "getId".equals(method) ? "realm-1" : null);
        KeycloakContext context = proxy(KeycloakContext.class, (method, args) -> "getRealm".equals(method) ? realm : null);
        KeycloakTransactionManager transactions = proxy(KeycloakTransactionManager.class, (method, args) -> "isActive".equals(method) ? active : null);
        return proxy(KeycloakSession.class, (method, args) -> switch (method) {
            case "getContext" -> context;
            case "getTransactionManager" -> transactions;
            default -> null;
        });
    }

    private interface Answer {
        Object answer(String method, Object[] args);
    }

    private static <T> T proxy(Class<T> type, Answer answer) {
        return type.cast(Proxy.newProxyInstance(SingleUseWritesTest.class.getClassLoader(), new Class<?>[] {type},
                (instance, method, args) -> answer.answer(method.getName(), args)));
    }
}
