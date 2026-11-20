// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PessimisticLockException;
import jakarta.persistence.TypedQuery;
import org.junit.jupiter.api.Test;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.jpa.entities.UserEntity;
import org.keycloak.storage.jpa.entity.FederatedUser;

class GuardTest {

    private record Query(String entity, List<String> ids, LockModeType lockMode, Object timeout) {
    }

    private final List<Query> queries = new ArrayList<>();

    /** D-116: the rows in USER_ENTITY first, then the federated user rows of the other users, both locked in ID order without waiting. */
    @Test
    void locksUserRowsThenFederatedUserRows() {
        KeycloakSession session = session(ids -> ids.contains("a") ? List.of(user("a")) : List.of(),
                ids -> ids.stream().filter(id -> id.startsWith("f:")).map(GuardTest::federatedUser).toList());

        Guard.Rows rows = new Guard().lock(session, List.of("a", "f:1:x", "z"), List.of());

        assertEquals(Set.of("a", "f:1:x"), rows.users());
        assertEquals(List.of(new Query("UserEntity", List.of("a", "f:1:x", "z"), LockModeType.PESSIMISTIC_WRITE, 0),
                new Query("FederatedUser", List.of("f:1:x", "z"), LockModeType.PESSIMISTIC_WRITE, 0)), queries);
    }

    @Test
    void skipsTheFederatedUserRowsWhenEveryUserHasARow() {
        KeycloakSession session = session(ids -> List.of(user("a")), ids -> {
            throw new AssertionError("no federated user query");
        });

        assertEquals(Set.of("a"), new Guard().lock(session, List.of("a"), List.of()).users());
    }

    @Test
    void heldFederatedUserRowFailsTheLock() {
        KeycloakSession session = session(ids -> List.of(), ids -> {
            throw new PessimisticLockException("held");
        });

        Guard.LockFailed failed = assertThrows(Guard.LockFailed.class, () -> new Guard().lock(session, List.of("f:1:x"), List.of()));
        assertInstanceOf(PessimisticLockException.class, failed.getCause());
    }

    private static UserEntity user(String id) {
        UserEntity user = new UserEntity();
        user.setId(id);
        return user;
    }

    private static FederatedUser federatedUser(String id) {
        FederatedUser user = new FederatedUser();
        user.setId(id);
        return user;
    }

    @SuppressWarnings("unchecked")
    private KeycloakSession session(Function<List<String>, List<UserEntity>> users, Function<List<String>, List<FederatedUser>> federated) {
        EntityManager em = proxy(EntityManager.class, (method, args) -> {
            if (!method.equals("createQuery")) {
                throw new UnsupportedOperationException(method);
            }
            String jpql = (String) args[0];
            String entity = jpql.contains("FROM UserEntity") ? "UserEntity" : jpql.contains("FROM FederatedUser") ? "FederatedUser" : "other";
            Object[] state = new Object[3];
            TypedQuery<Object>[] query = new TypedQuery[1];
            query[0] = proxy(TypedQuery.class, (name, queryArgs) -> switch (name) {
                case "setParameter" -> {
                    state[0] = List.copyOf((Collection<String>) queryArgs[1]);
                    yield query[0];
                }
                case "setLockMode" -> {
                    state[1] = queryArgs[0];
                    yield query[0];
                }
                case "setHint" -> {
                    state[2] = queryArgs[1];
                    yield query[0];
                }
                case "getResultList" -> {
                    List<String> ids = (List<String>) state[0];
                    queries.add(new Query(entity, ids, (LockModeType) state[1], state[2]));
                    yield switch (entity) {
                        case "UserEntity" -> users.apply(ids);
                        case "FederatedUser" -> federated.apply(ids);
                        default -> List.of();
                    };
                }
                default -> throw new UnsupportedOperationException(name);
            });
            return query[0];
        });
        JpaConnectionProvider jpa = proxy(JpaConnectionProvider.class, (method, args) -> em);
        return proxy(KeycloakSession.class, (method, args) -> {
            if (method.equals("getProvider") && args[0] == JpaConnectionProvider.class) {
                return jpa;
            }
            throw new UnsupportedOperationException(method);
        });
    }

    @FunctionalInterface
    private interface Handler {
        Object invoke(String method, Object[] args);
    }

    private static <T> T proxy(Class<T> type, Handler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (proxy, method, args) -> handler.invoke(method.getName(), args)));
    }
}
