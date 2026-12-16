// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import org.keycloak.events.EventType;

/**
 * Accesses the event type API without assuming that Keycloak implements it as an enum or an interface (D-332).
 */
public final class EventTypes {

    public enum SessionEvent {
        LOGIN, TOKEN, CLIENT_LOGIN, LOGOUT, OTHER
    }

    private static final Methods METHODS = methods();

    private EventTypes() {
    }

    public static SessionEvent sessionEvent(EventType type) {
        if (type == EventType.LOGIN) {
            return SessionEvent.LOGIN;
        }
        if (type == EventType.CODE_TO_TOKEN || type == EventType.REFRESH_TOKEN) {
            return SessionEvent.TOKEN;
        }
        if (type == EventType.CLIENT_LOGIN) {
            return SessionEvent.CLIENT_LOGIN;
        }
        if (type == EventType.LOGOUT) {
            return SessionEvent.LOGOUT;
        }
        return SessionEvent.OTHER;
    }

    public static String name(EventType type) {
        return (String) invoke(METHODS.name(), type);
    }

    /** Returns null only for an absent or unregistered event type. */
    public static EventType find(String name) {
        if (name == null) {
            return null;
        }
        try {
            return (EventType) METHODS.valueOf().invoke(null, name);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof IllegalArgumentException) {
                return null;
            }
            throw failure(e.getCause());
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Cannot look up a Keycloak event type", e);
        }
    }

    private static Object invoke(Method method, Object target) {
        try {
            return method.invoke(target);
        } catch (InvocationTargetException e) {
            throw failure(e.getCause());
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Cannot read a Keycloak event type", e);
        }
    }

    private static RuntimeException failure(Throwable cause) {
        if (cause instanceof Error error) {
            throw error;
        }
        if (cause instanceof RuntimeException runtime) {
            return runtime;
        }
        return new IllegalStateException("Keycloak's event type method failed", cause);
    }

    private static Methods methods() {
        try {
            return new Methods(EventType.class.getMethod("name"), EventType.class.getMethod("valueOf", String.class), null);
        } catch (ReflectiveOperationException | SecurityException e) {
            return new Methods(null, null, new IllegalStateException("Cannot find Keycloak's event type methods", e));
        }
    }

    private record Methods(Method nameMethod, Method valueOfMethod, RuntimeException error) {
        Method name() {
            if (error != null) {
                throw error;
            }
            return nameMethod;
        }

        Method valueOf() {
            if (error != null) {
                throw error;
            }
            return valueOfMethod;
        }
    }
}
