// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EventTypesTest {

    @TempDir
    Path directory;

    private static final String ENUM = """
            package org.keycloak.events;
            public enum EventType {
                LOGIN, CODE_TO_TOKEN, REFRESH_TOKEN, CLIENT_LOGIN, LOGOUT, OTHER
            }
            """;

    private static final String INTERFACE = """
            package org.keycloak.events;
            public interface EventType {
                EventType LOGIN = new Type("LOGIN");
                EventType CODE_TO_TOKEN = new Type("CODE_TO_TOKEN");
                EventType REFRESH_TOKEN = new Type("REFRESH_TOKEN");
                EventType CLIENT_LOGIN = new Type("CLIENT_LOGIN");
                EventType LOGOUT = new Type("LOGOUT");
                EventType CUSTOM = new Type("CUSTOM");
                String name();
                static EventType valueOf(String name) {
                    if (name.equals("LOGIN")) return LOGIN;
                    if (name.equals("CUSTOM")) return CUSTOM;
                    if (name.equals("FAIL")) throw new IllegalStateException("lookup failed");
                    throw new IllegalArgumentException(name);
                }
                static EventType customNamedLogin() { return new Type("LOGIN"); }
                static EventType broken() { return () -> { throw new IllegalStateException("name failed"); }; }
                record Type(String name) implements EventType {}
            }
            """;

    @Test
    void enumAndInterfaceShapesKeepBuiltInIdentityAndRegisteredLookup() throws Exception {
        checkShape(ENUM, false);
        checkShape(INTERFACE, true);
    }

    private void checkShape(String source, boolean interfaceShape) throws Exception {
        Path root = Files.createDirectories(directory.resolve(interfaceShape ? "interface" : "enum"));
        Path file = root.resolve("org/keycloak/events/EventType.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, source);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", root.toString(), file.toString()));

        try (URLClassLoader loader = new URLClassLoader(new URL[] { root.toUri().toURL() }, getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.equals("org.keycloak.events.EventType") && !name.startsWith("org.keycloak.events.EventType$")
                        && !name.equals(EventTypes.class.getName()) && !name.startsWith(EventTypes.class.getName() + "$")) {
                    return super.loadClass(name, resolve);
                }
                synchronized (getClassLoadingLock(name)) {
                    Class<?> loaded = findLoadedClass(name);
                    if (loaded == null && name.startsWith("org.keycloak.events.EventType")) {
                        loaded = findClass(name);
                    } else if (loaded == null) {
                        String path = name.replace('.', '/') + ".class";
                        try (InputStream in = getParent().getResourceAsStream(path)) {
                            byte[] bytes = in.readAllBytes();
                            loaded = defineClass(name, bytes, 0, bytes.length);
                        } catch (Exception e) {
                            throw new ClassNotFoundException(name, e);
                        }
                    }
                    if (resolve) {
                        resolveClass(loaded);
                    }
                    return loaded;
                }
            }
        }) {
            Class<?> type = loader.loadClass("org.keycloak.events.EventType");
            Class<?> compatibility = loader.loadClass(EventTypes.class.getName());
            Method classify = compatibility.getMethod("sessionEvent", type);
            Method name = compatibility.getMethod("name", type);
            Method find = compatibility.getMethod("find", String.class);
            for (String builtIn : new String[] { "LOGIN", "CODE_TO_TOKEN", "REFRESH_TOKEN", "CLIENT_LOGIN", "LOGOUT" }) {
                Object event = type.getField(builtIn).get(null);
                String expected = builtIn.equals("CODE_TO_TOKEN") || builtIn.equals("REFRESH_TOKEN") ? "TOKEN" : builtIn;
                assertEquals(expected, classify.invoke(null, event).toString());
                assertEquals(builtIn, name.invoke(null, event));
            }
            assertEquals(type.getField("LOGIN").get(null), find.invoke(null, "LOGIN"));
            assertNull(find.invoke(null, "UNKNOWN"));
            assertNull(find.invoke(null, new Object[] { null }));
            if (interfaceShape) {
                Object custom = type.getField("CUSTOM").get(null);
                assertEquals(custom, find.invoke(null, "CUSTOM"));
                assertEquals("CUSTOM", name.invoke(null, custom));
                assertEquals("OTHER", classify.invoke(null, type.getMethod("customNamedLogin").invoke(null)).toString());
                InvocationTargetException failedLookup = assertThrows(InvocationTargetException.class, () -> find.invoke(null, "FAIL"));
                assertInstanceOf(IllegalStateException.class, failedLookup.getCause());
                Object broken = type.getMethod("broken").invoke(null);
                InvocationTargetException failedName = assertThrows(InvocationTargetException.class, () -> name.invoke(null, broken));
                assertInstanceOf(IllegalStateException.class, failedName.getCause());
            }
        }
    }
}
