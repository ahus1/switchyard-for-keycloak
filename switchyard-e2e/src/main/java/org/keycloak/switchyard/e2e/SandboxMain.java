// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * The developer sandbox: the end-to-end environment in one foreground process (R-SBX-1 … R-SBX-7).
 * <p>
 * It starts the proxy and {@code BLUE}, writes URLs and credentials to the sandbox file, prints the URLs and the
 * file's path without secrets (C-11), and then reads commands from the console: {@code new} clones the {@code BLUE}
 * database and (re)starts {@code GREEN} on the clone; an empty line, {@code stop} or a signal stops the sandbox and
 * removes its containers.
 * <p>
 * Configuration, from environment variables: {@code SANDBOX_PUBLIC_URL} (default {@code http://localhost:8080}; the
 * admin consoles of {@code BLUE} and {@code GREEN} use the next two ports) and {@code SANDBOX_ENV_FILE} (default
 * {@code dev/.generated/sandbox.env}).
 */
public final class SandboxMain {

    public static final Path DEFAULT_ENV_FILE = Path.of("dev", ".generated", "sandbox.env");

    private SandboxMain() {
    }

    public static void main(String[] args) {
        System.setProperty("org.slf4j.simpleLogger.log.org.testcontainers", "warn");
        System.setProperty("org.slf4j.simpleLogger.log.tc", "warn");
        System.setProperty("org.slf4j.simpleLogger.log.com.github.dockerjava", "warn");
        String publicUrl = System.getenv().getOrDefault("SANDBOX_PUBLIC_URL", SandboxAddress.DEFAULT_PUBLIC_URL);
        Path envFile = Path.of(System.getenv().getOrDefault("SANDBOX_ENV_FILE", DEFAULT_ENV_FILE.toString()));
        run(SandboxAddress.of(publicUrl), envFile, new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)), System.out);
    }

    /**
     * Runs the sandbox until the console asks it to stop; at the end of the input it waits for a signal instead, so the
     * sandbox can also run in the background.
     */
    public static void run(SandboxAddress address, Path envFile, BufferedReader console, PrintStream out) {
        run(address, envFile, console, out, environment -> {
        });
    }

    static void run(SandboxAddress address, Path envFile, BufferedReader console, PrintStream out, Consumer<SwitchyardEnvironment> started) {
        out.println("Starting the sandbox at " + address.publicUrl() + "; the first start downloads the images and takes a few minutes …");
        long start = System.nanoTime();
        // R-SBX-14: one line per component that is ready, also while GREEN starts later
        SwitchyardEnvironment environment = SwitchyardEnvironment.startSandbox(address,
                line -> out.printf("[%4ds] %s%n", Duration.ofNanos(System.nanoTime() - start).toSeconds(), line));
        AtomicBoolean closed = new AtomicBoolean();
        CountDownLatch stopped = new CountDownLatch(1);
        Runnable stop = () -> {
            if (closed.compareAndSet(false, true)) {
                environment.close();
                deleteQuietly(envFile);
                out.println("Sandbox stopped.");
            }
            stopped.countDown();
        };
        Runtime.getRuntime().addShutdownHook(new Thread(stop, "sandbox-shutdown"));
        try {
            started.accept(environment);
            writeEnvFile(environment, address, envFile);
            out.println("Public URL:        " + address.publicUrl());
            out.println("Management URL:    " + address.managementUrl());
            out.println("BLUE admin console: " + address.adminUrl("BLUE") + "/admin/");
            out.println("GREEN admin console: " + address.adminUrl("GREEN") + "/admin/ (after 'green')");
            out.println("Jaeger UI:         " + address.jaegerUrl());
            out.println("Credentials:       " + envFile.toAbsolutePath());
            if (SwitchyardEnvironment.DEBUG) {
                out.println("Debug ports:       BLUE " + address.host() + ":" + address.debugPort("BLUE")
                        + ", GREEN " + address.host() + ":" + address.debugPort("GREEN") + " (after 'green')"
                        + ", proxy " + address.host() + ":" + address.debugPort("proxy"));
            }
            out.println("Commands: 'green' clones the BLUE database and starts GREEN; Enter or 'stop' stops the sandbox.");
            if (commands(environment, console, out)) {
                stopped.await();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            stop.run();
        }
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            // the file holds the secrets of containers that no longer exist
        }
    }

    /** Returns {@code true} when the input ended without a stop command. */
    private static boolean commands(SwitchyardEnvironment environment, BufferedReader console, PrintStream out) {
        try {
            String line;
            while ((line = console.readLine()) != null) {
                switch (line.strip()) {
                    case "", "stop" -> {
                        return false;
                    }
                    case "green" -> startGreen(environment, out);
                    default -> out.println("Unknown command '" + line.strip() + "'; use 'green' or 'stop'.");
                }
            }
            out.println("Console closed; stop the sandbox with a signal (Ctrl+C).");
            return true;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void startGreen(SwitchyardEnvironment environment, PrintStream out) {
        String mode = environment.proxy().status().path("mode").asText();
        if (!"BLUE".equals(mode)) {
            out.println("The proxy is in mode " + mode + "; switch back to BLUE before replacing GREEN.");
            return;
        }
        try {
            if (environment.greenNode() != null) {
                out.println("Stopping GREEN …");
                environment.stopGreen();
            }
            out.println("Cloning the BLUE database and starting GREEN …");
            environment.cloneBlueDatabase();
            environment.startGreen();
            out.println("GREEN is running.");
        } catch (RuntimeException e) {
            out.println("Starting GREEN failed: " + e.getMessage());
        }
    }

    /** Writes the sandbox file in shell {@code KEY=value} format, readable by the owner only (R-SBX-3). */
    static void writeEnvFile(SwitchyardEnvironment environment, SandboxAddress address, Path file) {
        Secrets secrets = environment.secrets();
        Map<String, String> values = new LinkedHashMap<>();
        values.put("PUBLIC_URL", address.publicUrl());
        values.put("MANAGEMENT_URL", address.managementUrl());
        values.put("BLUE_ADMIN_URL", address.adminUrl("BLUE") + "/admin/");
        values.put("GREEN_ADMIN_URL", address.adminUrl("GREEN") + "/admin/");
        values.put("JAEGER_URL", address.jaegerUrl());
        values.put("ADMIN_USERNAME", "admin");
        values.put("ADMIN_PASSWORD", secrets.adminPassword());
        values.put("REALM", SwitchyardEnvironment.REALM);
        values.put("ACCOUNT_URL", address.publicUrl() + "/realms/" + SwitchyardEnvironment.REALM + "/account/");
        values.put("TEST_USERNAME", SwitchyardEnvironment.USERNAME);
        values.put("TEST_PASSWORD", secrets.userPassword());
        values.put("CLIENT_ID", SwitchyardEnvironment.CLIENT_ID);
        values.put("CLIENT_SECRET", secrets.clientSecret());
        values.put("SWITCHYARD_SECRET", secrets.switchyardSecret());
        // R-SBX-11: the key that both clusters encrypt and decrypt items with
        values.put("ENCRYPTION_KEY", secrets.encryptionKey());
        values.put("LDAP_URL", address.ldapUrl());
        values.put("LDAP_BIND_DN", SwitchyardEnvironment.LDAP_BIND_DN);
        values.put("LDAP_BIND_PASSWORD", secrets.ldapAdminPassword());
        values.put("LDAP_REALM", SwitchyardEnvironment.LDAP_REALM);
        values.put("LDAP_ACCOUNT_URL", address.publicUrl() + "/realms/" + SwitchyardEnvironment.LDAP_REALM + "/account/");
        values.put("LDAP_USERNAME", SwitchyardEnvironment.LDAP_SANDBOX_USER);
        values.put("LDAP_PASSWORD", secrets.userPassword());
        StringBuilder content = new StringBuilder("# Generated by the sandbox; contains secrets, do not commit (C-11).\n");
        values.forEach((key, value) -> content.append(key).append("='").append(value).append("'\n"));
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Files.deleteIfExists(file);
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(file, content);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
