// SPDX-License-Identifier: Apache-2.0
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Checks the shutdown delay and timeout of the packaged proxy JAR for each role (feature 038, T-399, R-PRX-145, R-PRX-50, D-354).
 * Usage: {@code java dev/ShutdownDefaultsCheck.java switchyard-proxy/target/switchyard-proxy-<version>-runner.jar}.
 * <p>
 * The delay is measured without a request in flight, as the time between Quarkus's debug line "Attempting to gracefully shutdown" and the role's own stop line.
 * The timeout is measured with a request in flight, as the time from the stop signal to the exit, which is the delay plus the timeout.
 * For the proxy the request is a public request with a path of its own that a backend never answers, and the check waits until the backend has seen that path.
 * For the controller it is the long poll of a connected proxy, which the controller holds for ten seconds and does not yet wake on a stop;
 * a forwarder between the proxy and the controller shows that a poll has been pending for a second before the check signals the stop.
 * With each delay known from the idle runs, an exit at their sum proves the timeout, and that an override of one value leaves the other at its role's default.
 * <p>
 * At most four scenarios run at once, each with one or two JVMs, and the run takes about half a minute.
 * The working files are in a directory of their own under {@code dev/.generated/shutdown-check}, which stays only after a failure, and every process, server and thread ends with the run.
 */
public class ShutdownDefaultsCheck {

    static final int PARALLEL = 4;
    static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss,SSS");
    static final String SECRET = UUID.randomUUID() + "-" + UUID.randomUUID();
    static final AtomicInteger INSTANCES = new AtomicInteger();
    static final List<Process> PROCESSES = new CopyOnWriteArrayList<>();
    static final List<HttpServer> SERVERS = new CopyOnWriteArrayList<>();
    static final Map<String, int[]> PORTS = new ConcurrentHashMap<>();
    static final Set<String> SLOW_PATHS = ConcurrentHashMap.newKeySet();

    static Path work;
    static String jar;
    static int slowBackendPort;

    record Stop(double delaySeconds, double exitSeconds) {
    }

    @FunctionalInterface
    interface Scenario {
        List<String> run() throws Exception;
    }

    public static void main(String[] args) throws Exception {
        jar = Path.of(args[0]).toAbsolutePath().toString();
        Path parent = Path.of("dev", ".generated", "shutdown-check").toAbsolutePath();
        Files.createDirectories(parent);
        work = Files.createTempDirectory(parent, "run-");
        Runtime.getRuntime().addShutdownHook(new Thread(ShutdownDefaultsCheck::killAll));
        ExecutorService pool = Executors.newFixedThreadPool(PARALLEL);
        List<String> failures = new ArrayList<>();
        try {
            slowBackendPort = slowBackend();
            Process shared = launch("shared-controller", "controller", Map.of(), List.of(), null);
            waitReady("shared-controller", shared);
            int sharedPort = PORTS.get("shared-controller")[0];

            Map<String, Scenario> scenarios = new LinkedHashMap<>();
            scenarios.put("proxy defaults, request in flight: exit after delay 5s plus timeout 20s", () -> proxy("p-default", sharedPort, Map.of(), 25));
            scenarios.put("proxy delay 1s, request in flight: exit after 1s plus the default 20s", () -> proxy("p-delay", sharedPort, Map.of("QUARKUS_SHUTDOWN_DELAY", "1s"), 21));
            scenarios.put("proxy timeout 3s, request in flight: exit after the default 5s plus 3s", () -> proxy("p-timeout", sharedPort, Map.of("QUARKUS_SHUTDOWN_TIMEOUT", "3s"), 8));
            scenarios.put("controller defaults, poll in flight: exit after delay 1s plus timeout 5s", () -> controller("c-default", Map.of(), 6));
            scenarios.put("controller delay 3s, poll in flight: exit after 3s plus the default 5s", () -> controller("c-delay", Map.of("QUARKUS_SHUTDOWN_DELAY", "3s"), 8));
            scenarios.put("controller timeout 2s, poll in flight: exit after the default 1s plus 2s", () -> controller("c-timeout", Map.of("QUARKUS_SHUTDOWN_TIMEOUT", "2s"), 3));
            scenarios.put("idle proxy: delay 5s", () -> idle("pi-default", "proxy", sharedPort, Map.of(), List.of(), 5));
            scenarios.put("idle proxy with delay 1s", () -> idle("pi-delay", "proxy", sharedPort, Map.of("QUARKUS_SHUTDOWN_DELAY", "1s"), List.of(), 1));
            scenarios.put("idle controller: delay 1s", () -> idle("ci-default", "controller", 0, Map.of(), List.of(), 1));
            scenarios.put("idle controller with delay 3s", () -> idle("ci-delay", "controller", 0, Map.of("QUARKUS_SHUTDOWN_DELAY", "3s"), List.of(), 3));
            scenarios.put("proxy in the dev profile: no delay", () -> idle("p-dev", "proxy", sharedPort, Map.of(), List.of("-Dquarkus.profile=dev"), 0));
            scenarios.put("proxy in the test profile: no delay", () -> idle("p-test", "proxy", sharedPort, Map.of(), List.of("-Dquarkus.profile=test"), 0));
            scenarios.put("controller in the dev profile: no delay", () -> idle("c-dev", "controller", 0, Map.of(), List.of("-Dquarkus.profile=dev"), 0));
            scenarios.put("controller in the test profile: no delay", () -> idle("c-test", "controller", 0, Map.of(), List.of("-Dquarkus.profile=test"), 0));
            scenarios.put("a missing role refuses the start", () -> refused("v-missing", null));
            scenarios.put("an invalid role refuses the start", () -> refused("v-invalid", "monolith"));

            Map<String, Future<List<String>>> futures = new LinkedHashMap<>();
            scenarios.forEach((name, scenario) -> futures.put(name, pool.submit(scenario::run)));
            for (var future : futures.entrySet()) {
                List<String> problems;
                try {
                    problems = future.getValue().get(3, TimeUnit.MINUTES);
                } catch (ExecutionException e) {
                    problems = List.of("failed: " + e.getCause());
                } catch (TimeoutException e) {
                    future.getValue().cancel(true);
                    problems = List.of("did not finish within 3 minutes");
                }
                System.out.println((problems.isEmpty() ? "ok     " : "FAILED ") + future.getKey() + (problems.isEmpty() ? "" : ": " + problems));
                failures.addAll(problems);
            }
        } catch (Exception e) {
            failures.add("the check itself failed: " + e);
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(10, TimeUnit.SECONDS);
            killAll();
        }
        if (failures.isEmpty()) {
            deleteWork();
            System.exit(0);
        }
        System.err.println("Logs are in " + work);
        System.exit(1);
    }

    static void killAll() {
        PROCESSES.forEach(Process::destroyForcibly);
        for (Process process : PROCESSES) {
            try {
                process.waitFor(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        SERVERS.forEach(server -> server.stop(0));
    }

    static void deleteWork() throws IOException {
        try (Stream<Path> files = Files.walk(work)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
    }

    static HttpServer serve(HttpServer server) {
        server.setExecutor(Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable);
            thread.setDaemon(true);
            return thread;
        }));
        server.start();
        SERVERS.add(server);
        return server;
    }

    /** A backend that answers the extension paths at once and never answers any other path, but records it. */
    static int slowBackend() throws IOException {
        HttpServer backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.contains("/switchyard/")) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            SLOW_PATHS.add(path);
            try {
                Thread.sleep(120_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        return serve(backend).getAddress().getPort();
    }

    /** Forwards everything to the controller and records the polls that it has not answered yet, as the controller holds them. */
    record Tap(int port, Map<Integer, Long> pendingPolls) {

        static Tap inFrontOf(int controllerPort) throws IOException {
            Map<Integer, Long> pending = new ConcurrentHashMap<>();
            AtomicInteger ids = new AtomicInteger();
            HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> forward(exchange, client, controllerPort, pending, ids.incrementAndGet()));
            return new Tap(serve(server).getAddress().getPort(), pending);
        }

        private static void forward(HttpExchange exchange, HttpClient client, int controllerPort, Map<Integer, Long> pending, int id) throws IOException {
            boolean poll = exchange.getRequestURI().getPath().endsWith("/proxy/poll");
            try {
                var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + controllerPort + exchange.getRequestURI()))
                        .method(exchange.getRequestMethod(), HttpRequest.BodyPublishers.ofByteArray(exchange.getRequestBody().readAllBytes()));
                for (String header : List.of("Authorization", "Content-Type")) {
                    String value = exchange.getRequestHeaders().getFirst(header);
                    if (value != null) {
                        request.header(header, value);
                    }
                }
                if (poll) {
                    pending.put(id, System.nanoTime());
                }
                HttpResponse<byte[]> response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
                response.headers().firstValue("Content-Type").ifPresent(type -> exchange.getResponseHeaders().set("Content-Type", type));
                exchange.sendResponseHeaders(response.statusCode(), response.body().length == 0 ? -1 : response.body().length);
                if (response.body().length > 0) {
                    exchange.getResponseBody().write(response.body());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                exchange.sendResponseHeaders(502, -1);
            } finally {
                pending.remove(id);
                exchange.close();
            }
        }

        /** Waits until a poll has been pending for at least a second, so the controller really holds it. */
        void awaitHeldPoll(String name) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (System.nanoTime() < deadline) {
                if (pendingPolls.values().stream().anyMatch(since -> System.nanoTime() - since >= TimeUnit.SECONDS.toNanos(1))) {
                    return;
                }
                Thread.sleep(50);
            }
            throw new IllegalStateException(name + ": no poll was held for a second; see " + work.resolve(name + ".log"));
        }
    }

    static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** Starts the JAR in the given role and registers the process for cleanup; the proxy role needs the controller's port. */
    static Process launch(String name, String role, Map<String, String> env, List<String> jvmArgs, Integer controllerPort) throws Exception {
        PORTS.put(name, new int[] {freePort(), freePort()});
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx192m"));
        command.addAll(jvmArgs);
        command.addAll(List.of("-jar", jar));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(work.resolve(name + ".log").toFile());
        Map<String, String> environment = builder.environment();
        environment.keySet().removeIf(key -> key.startsWith("QUARKUS_") || key.startsWith("SWITCHYARD_"));
        if (role != null) {
            environment.put("SWITCHYARD_ROLE", role);
        }
        environment.put("SWITCHYARD_SECRET", SECRET);
        environment.put("SWITCHYARD_CLUSTERS_BLUE_URL", "http://127.0.0.1:" + slowBackendPort);
        environment.put("SWITCHYARD_CLUSTERS_GREEN_URL", "http://127.0.0.1:" + slowBackendPort);
        environment.put("SWITCHYARD_STATE_DIRECTORY", work.resolve(name + "-state").toString());
        environment.put("SWITCHYARD_QUEUE_SPILL_DIRECTORY", work.resolve(name + "-spill").toString());
        environment.put("QUARKUS_HTTP_PORT", Integer.toString(PORTS.get(name)[0]));
        environment.put("QUARKUS_MANAGEMENT_PORT", Integer.toString(PORTS.get(name)[1]));
        environment.put("QUARKUS_LOG_CATEGORY__IO_QUARKUS_RUNTIME__LEVEL", "DEBUG");
        if (controllerPort != null) {
            environment.put("SWITCHYARD_CONTROLLER_URL", "http://127.0.0.1:" + controllerPort);
            environment.put("SWITCHYARD_INSTANCE_ID", "check-" + INSTANCES.incrementAndGet());
        }
        environment.putAll(env);
        Process process = builder.start();
        PROCESSES.add(process);
        return process;
    }

    static int status(String url) throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            return http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }

    static void waitReady(String name, Process process) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < deadline && process.isAlive()) {
            try {
                if (status("http://127.0.0.1:" + PORTS.get(name)[1] + "/q/health/ready") == 200) {
                    return;
                }
            } catch (IOException e) {
                // not up yet
            }
            Thread.sleep(200);
        }
        throw new IllegalStateException(name + " did not become ready; see " + work.resolve(name + ".log"));
    }

    /** Sends the stop signal, waits for the exit, and reads the delay from the log. */
    static Stop stop(String name, Process process) throws Exception {
        long start = System.nanoTime();
        process.destroy();
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            throw new IllegalStateException(name + " did not exit within 60 seconds");
        }
        double exit = (System.nanoTime() - start) / 1e9;
        LocalDateTime signalled = null;
        LocalDateTime stopping = null;
        for (String line : Files.readAllLines(work.resolve(name + ".log"))) {
            if (line.length() > 23 && line.contains("Attempting to gracefully shutdown")) {
                signalled = LocalDateTime.parse(line.substring(0, 23), STAMP);
            } else if (signalled != null && stopping == null && line.contains("Shutting down the ")) {
                stopping = LocalDateTime.parse(line.substring(0, 23), STAMP);
            }
        }
        if (signalled == null || stopping == null) {
            throw new IllegalStateException(name + " logged no shutdown steps; see " + work.resolve(name + ".log"));
        }
        return new Stop(Duration.between(signalled, stopping).toMillis() / 1000.0, exit);
    }

    static List<String> within(String what, double actual, double expected) {
        return actual >= expected - 0.3 && actual <= expected + (what.equals("the delay") ? 1.0 : 3.0) ? List.of()
                : List.of(String.format("%s was %.2fs, expected about %.1fs", what, actual, expected));
    }

    /** A proxy with a public request in flight that its backend never answers: the exit comes at the delay plus the timeout. */
    static List<String> proxy(String name, int controllerPort, Map<String, String> env, double exit) throws Exception {
        Process process = launch(name, "proxy", env, List.of(), controllerPort);
        waitReady(name, process);
        String path = "/realms/slow-" + name;
        try (HttpClient client = HttpClient.newHttpClient()) {
            client.sendAsync(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + PORTS.get(name)[0] + path)).build(), HttpResponse.BodyHandlers.discarding());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!SLOW_PATHS.contains(path) && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            if (!SLOW_PATHS.contains(path)) {
                return List.of("the public request " + path + " did not reach the backend; see " + work.resolve(name + ".log"));
            }
            return within("the exit", stop(name, process).exitSeconds(), exit);
        }
    }

    /** A controller with a connected proxy, whose long poll is in flight: the exit comes at the delay plus the timeout, as the poll outlasts both. */
    static List<String> controller(String name, Map<String, String> env, double exit) throws Exception {
        Process process = launch(name, "controller", env, List.of(), null);
        waitReady(name, process);
        Tap tap = Tap.inFrontOf(PORTS.get(name)[0]);
        Process proxy = launch(name + "-proxy", "proxy", Map.of(), List.of(), tap.port());
        waitReady(name + "-proxy", proxy);
        tap.awaitHeldPoll(name);
        return within("the exit", stop(name, process).exitSeconds(), exit);
    }

    /** A role without a request in flight, in a profile or with an override: the gap between the signal and the stop line is the delay. */
    static List<String> idle(String name, String role, int controllerPort, Map<String, String> env, List<String> jvmArgs, double delay) throws Exception {
        Process process = launch(name, role, env, jvmArgs, role.equals("proxy") ? controllerPort : null);
        waitReady(name, process);
        return within("the delay", stop(name, process).delaySeconds(), delay);
    }

    /** A start without a valid role fails, names the option and starts no server. */
    static List<String> refused(String name, String role) throws Exception {
        Process process = launch(name, role, Map.of(), List.of(), null);
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            return List.of("the process still ran after 60 seconds");
        }
        String log = Files.readString(work.resolve(name + ".log"));
        List<String> problems = new ArrayList<>();
        if (process.exitValue() == 0) {
            problems.add("the process exited with 0");
        }
        if (!log.contains("switchyard.role")) {
            problems.add("the log does not name switchyard.role");
        }
        if (log.contains("Listening on")) {
            problems.add("the server started");
        }
        return problems;
    }
}
