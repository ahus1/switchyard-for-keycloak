// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.user;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.keycloak.models.UserModel;

/**
 * A user without import as the apply and the resync see it: its ID and its federation link, without calling the user federation provider
 * (D-114, R-RSY-1).
 * <p>
 * Every other read answers {@code null}, {@code false}, zero or empty, and every write throws, so a change can only go through
 * federated storage. A dynamic proxy, because Keycloak adds methods to {@link UserModel} between versions.
 */
public final class DetachedFederatedUser implements InvocationHandler {

    private static final Set<String> WRITE_PREFIXES = Set.of("set", "add", "remove", "grant", "delete", "join", "leave");

    private final String id;
    private final String federationLink;
    private final String username;

    private DetachedFederatedUser(String id, String federationLink, String username) {
        this.id = id;
        this.federationLink = federationLink;
        this.username = username;
    }

    public static UserModel of(String id, String federationLink) {
        return of(id, federationLink, null);
    }

    /**
     * A detached user that answers a username, for the user cache's eviction: Keycloak 26.6.4 requires one for its invalidation event, and the
     * eviction of the ID's entry is what counts, as the apply never changes the username.
     */
    public static UserModel of(String id, String federationLink, String username) {
        return (UserModel) Proxy.newProxyInstance(UserModel.class.getClassLoader(), new Class<?>[] {UserModel.class},
                new DetachedFederatedUser(id, federationLink, username));
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) {
        String name = method.getName();
        switch (name) {
            case "getId":
                return id;
            case "getUsername":
                return username;
            case "getFederationLink":
                return federationLink;
            case "isFederated":
                return federationLink != null;
            case "equals":
                return args[0] instanceof UserModel other && id.equals(other.getId());
            case "hashCode":
                return id.hashCode();
            case "toString":
                return "DetachedFederatedUser[" + id + "]";
            default:
                break;
        }
        if (WRITE_PREFIXES.stream().anyMatch(name::startsWith)) {
            throw new UnsupportedOperationException("the apply writes user " + id + " through federated storage, not with " + name);
        }
        return empty(method.getReturnType());
    }

    private static Object empty(Class<?> type) {
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == Stream.class) {
            return Stream.empty();
        }
        if (type == Map.class) {
            return Map.of();
        }
        if (type == List.class || type == Collection.class) {
            return List.of();
        }
        if (type == Set.class) {
            return Set.of();
        }
        return null;
    }
}
