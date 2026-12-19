// SPDX-License-Identifier: Apache-2.0
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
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
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * Checks the shutdown delay and timeout of the packaged proxy JAR for each role (feature 038, T-399, R-PRX-145, R-PRX-50, D-354).
 * Usage: {@code java dev/ShutdownDefaultsCheck.java switchyard-proxy/target/switchyard-proxy-<version>-runner.jar}.
 * <p>
 * The delay is measured without a request in flight, as the time between Quarkus's debug line "Attempting to gracefully shutdown" and the role's own stop line.
 * The timeout is measured with a request in flight, as the time from the stop signal to the exit, which is the delay plus the timeout.
 * For the proxy the request is a public request with a path of its own that a backend never answers, and the check waits until the backend has seen that path.
 * For the controller it is an authenticated request whose body never arrives: the check sends its headers with {@code Expect: 100-continue}, so the controller's {@code 100 Continue}
 * shows that its route runs, and Quarkus's line "Waiting for HTTP requests to complete" shows that the stop waits for it.
 * The controller wakes the polls of its proxies at the stop, so a long poll cannot serve for this.
 * With each delay known from the idle runs, an exit at their sum proves the timeout, and that an override of one value leaves the other at its role's default.
 * <p>
 * A separate scenario checks the wake-up itself (feature 038, T-400, R-PRX-145, R-PRX-146): a forwarder between a real proxy and the controller records each poll,
 * and shows that the held poll is answered with the shutdown signal right after the stop signal although the delay is long, and that the proxy polls again about five seconds later.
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
            scenarios.put("controller defaults, request in flight: exit after delay 1s plus timeout 5s", () -> controller("c-default", Map.of(), 6));
            scenarios.put("controller delay 3s, request in flight: exit after 3s plus the default 5s", () -> controller("c-delay", Map.of("QUARKUS_SHUTDOWN_DELAY", "3s"), 8));
            scenarios.put("controller timeout 2s, request in flight: exit after the default 1s plus 2s", () -> controller("c-timeout", Map.of("QUARKUS_SHUTDOWN_TIMEOUT", "2s"), 3));
            scenarios.put("controller delay 8s: the held poll is answered with the signal at the stop and the proxy polls again about five seconds later", () -> wake("c-wake", 8));
            scenarios.put("proxy delay 1s, controller reachable: the departure comes after the delay and is recorded", () -> departure("d-ok", Map.of("QUARKUS_SHUTDOWN_DELAY", "1s", "QUARKUS_SHUTDOWN_TIMEOUT", "8s"), 0, false, 1, 1, true, 3));
            scenarios.put("proxy delay 1s, controller unavailable for 4s: the departure is retried and recorded", () -> departure("d-retry", Map.of("QUARKUS_SHUTDOWN_DELAY", "1s", "QUARKUS_SHUTDOWN_TIMEOUT", "12s"), 4.5, false, 3, 20, true, 9));
            scenarios.put("proxy delay 1s, timeout 3s, request in flight: no extra wait after the shared timeout", () -> departure("d-drain", Map.of("QUARKUS_SHUTDOWN_DELAY", "1s", "QUARKUS_SHUTDOWN_TIMEOUT", "3s"), 0, true, 0, 1, null, 5.5));
            scenarios.put("proxy delay 1s, timeout 60s, controller unavailable: the departure ends 20s after the request wait", () -> departure("d-cap", Map.of("QUARKUS_SHUTDOWN_DELAY", "1s", "QUARKUS_SHUTDOWN_TIMEOUT", "60s"), 1_000, false, 10, 40, false, 23));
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

    /** One poll of a proxy as the forwarder saw it; {@code end} is zero while the controller holds it, and {@code signal} is the value of {@code controllerShuttingDown} in the answer. */
    static final class PollRecord {
        final long start = System.nanoTime();
        volatile long end;
        volatile int status;
        volatile String signal;
    }

    /** Forwards everything to the controller and records each poll, and the ones that it has not answered yet, as the controller holds them. */
    record Tap(int port, Map<Integer, Long> pendingPolls, List<PollRecord> polls, List<PollRecord> departures, AtomicLong refuseDeparturesUntil) {

        static Tap inFrontOf(int controllerPort) throws IOException {
            Map<Integer, Long> pending = new ConcurrentHashMap<>();
            List<PollRecord> polls = new CopyOnWriteArrayList<>();
            List<PollRecord> departures = new CopyOnWriteArrayList<>();
            AtomicLong refuseUntil = new AtomicLong(Long.MIN_VALUE);
            AtomicInteger ids = new AtomicInteger();
            HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> forward(exchange, client, controllerPort, pending, polls, departures, refuseUntil, ids.incrementAndGet()));
            return new Tap(serve(server).getAddress().getPort(), pending, polls, departures, refuseUntil);
        }

        private static void forward(HttpExchange exchange, HttpClient client, int controllerPort, Map<Integer, Long> pending, List<PollRecord> polls, List<PollRecord> departures,
                AtomicLong refuseUntil, int id) throws IOException {
            boolean poll = exchange.getRequestURI().getPath().endsWith("/proxy/poll");
            boolean departure = exchange.getRequestURI().getPath().endsWith("/proxy/depart");
            PollRecord record = poll || departure ? new PollRecord() : null;
            if (poll) {
                polls.add(record);
            }
            if (departure) {
                departures.add(record);
                if (System.nanoTime() - refuseUntil.get() < 0) {
                    exchange.getRequestBody().readAllBytes();
                    record.status = 503;
                    record.end = System.nanoTime();
                    exchange.sendResponseHeaders(503, -1);
                    exchange.close();
                    return;
                }
            }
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
                if (departure) {
                    record.status = response.statusCode();
                    record.end = System.nanoTime();
                }
                if (poll) {
                    var signal = java.util.regex.Pattern.compile("\"controllerShuttingDown\":(true|false)").matcher(new String(response.body(), StandardCharsets.UTF_8));
                    record.status = response.statusCode();
                    record.signal = signal.find() ? signal.group(1) : null;
                    record.end = System.nanoTime();
                }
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

    interface Observation {
        void run() throws Exception;
    }

    /** Sends the stop signal, waits for the exit, and reads the delay from the log. */
    static Stop stop(String name, Process process) throws Exception {
        return stop(name, process, () -> {
        });
    }

    /** As above, and {@code meanwhile} observes what happens after the signal, before the wait for the exit. */
    static Stop stop(String name, Process process, Observation meanwhile) throws Exception {
        long start = System.nanoTime();
        process.destroy();
        meanwhile.run();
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

    /**
     * A controller with a request in flight that never completes, as its body does not arrive: the exit comes at the delay plus the timeout.
     * The controller's {@code 100 Continue} shows that the request reached its route before the stop signal.
     */
    static List<String> controller(String name, Map<String, String> env, double exit) throws Exception {
        Process process = launch(name, "controller", env, List.of(), null);
        waitReady(name, process);
        try (Socket socket = new Socket("127.0.0.1", PORTS.get(name)[0])) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(("POST /q/switchyard/queue/purge HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer " + SECRET
                    + "\r\nContent-Type: application/json\r\nContent-Length: 1000\r\nExpect: 100-continue\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            String answer = new String(socket.getInputStream().readNBytes(25), StandardCharsets.US_ASCII);
            if (!answer.startsWith("HTTP/1.1 100")) {
                return List.of("the controller did not accept the request before its body: " + answer.strip() + "; see " + work.resolve(name + ".log"));
            }
            socket.getOutputStream().write("{\"target\":".getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            List<String> problems = new ArrayList<>(within("the exit", stop(name, process).exitSeconds(), exit));
            if (!Files.readString(work.resolve(name + ".log")).contains("Waiting for HTTP requests to complete")) {
                problems.add("Quarkus did not wait for the request in flight; see " + work.resolve(name + ".log"));
            }
            return problems;
        }
    }

    /**
     * A controller with a connected proxy behind a forwarder, in a long delay.
     * The held poll is answered with the signal soon after the stop signal and not at the end of the delay, the next one at once with the signal, and the proxy polls again about five seconds later.
     */
    static List<String> wake(String name, int delaySeconds) throws Exception {
        Process process = launch(name, "controller", Map.of("QUARKUS_SHUTDOWN_DELAY", delaySeconds + "s"), List.of(), null);
        waitReady(name, process);
        Tap tap = Tap.inFrontOf(PORTS.get(name)[0]);
        Process proxy = launch(name + "-proxy", "proxy", Map.of(), List.of(), tap.port());
        waitReady(name + "-proxy", proxy);
        tap.awaitHeldPoll(name);
        List<String> problems = new ArrayList<>();
        PollRecord held = tap.polls().stream().filter(poll -> poll.end == 0).findFirst().orElseThrow(() -> new IllegalStateException("no poll was held"));
        if (tap.polls().stream().filter(poll -> poll.end != 0).anyMatch(poll -> !"false".equals(poll.signal))) {
            problems.add("a poll before the stop carried the signal");
        }
        long signalled = System.nanoTime();
        Stop stop = stop(name, process, () -> {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (tap.polls().stream().noneMatch(poll -> poll.start > held.start && poll.end != 0) && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
        });
        double woken = (held.end - signalled) / 1e9;
        if (held.end == 0 || woken > 2.5 || woken < 0 || !"true".equals(held.signal) || held.status != 200) {
            problems.add(String.format("the held poll was answered after %.2fs with status %d and signal %s, expected within 2.5s, 200 and true", woken, held.status, held.signal));
        }
        List<PollRecord> next = tap.polls().stream().filter(poll -> poll.start > held.start).toList();
        if (next.isEmpty()) {
            problems.add("the proxy did not poll again before the controller stopped");
        } else {
            PollRecord again = next.get(0);
            double gap = (again.start - held.end) / 1e9;
            double answered = (again.end - again.start) / 1e9;
            if (gap < 3.0 || gap > 7.5) {
                problems.add(String.format("the proxy polled again after %.2fs, expected about five seconds", gap));
            }
            if (again.end == 0 || answered > 2.0 || !"true".equals(again.signal)) {
                problems.add(String.format("the new poll was answered after %.2fs with signal %s, expected at once and true", answered, again.signal));
            }
        }
        problems.addAll(within("the exit", stop.exitSeconds(), delaySeconds));
        proxy.destroyForcibly();
        return problems;
    }

    /**
     * A proxy behind a forwarder to a running controller, stopped with the given delay and timeout: the forwarder records its departure attempts and can refuse them for a while.
     * The first attempt may come only after the delay, as Quarkus waits for it before the shutdown event, so the client is still usable at that point.
     * {@code recorded} is null when either result is acceptable.
     */
    static List<String> departure(String name, Map<String, String> env, double refuseSeconds, boolean requestInFlight, int minAttempts, int maxAttempts, Boolean recorded,
            double maxExit) throws Exception {
        Process controller = launch(name, "controller", Map.of(), List.of(), null);
        waitReady(name, controller);
        Tap tap = Tap.inFrontOf(PORTS.get(name)[0]);
        Process proxy = launch(name + "-proxy", "proxy", env, List.of(), tap.port());
        waitReady(name + "-proxy", proxy);
        tap.awaitHeldPoll(name);
        HttpClient publicClient = requestInFlight ? HttpClient.newHttpClient() : null;
        long signalled;
        Stop stop;
        try {
            if (requestInFlight) {
                String path = "/realms/slow-" + name;
                publicClient.sendAsync(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + PORTS.get(name + "-proxy")[0] + path)).build(), HttpResponse.BodyHandlers.discarding());
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!SLOW_PATHS.contains(path) && System.nanoTime() < deadline) {
                    Thread.sleep(50);
                }
                if (!SLOW_PATHS.contains(path)) {
                    return List.of("the public request " + path + " did not reach the backend");
                }
            }
            signalled = System.nanoTime();
            tap.refuseDeparturesUntil().set(signalled + (long) (refuseSeconds * 1e9));
            stop = stop(name + "-proxy", proxy);
        } finally {
            if (publicClient != null) {
                proxy.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
                publicClient.close();
            }
        }
        List<String> problems = new ArrayList<>(stop.exitSeconds() <= maxExit ? List.of() : List.of(String.format("the exit came after %.2fs, expected within %.1fs", stop.exitSeconds(), maxExit)));
        List<PollRecord> attempts = tap.departures();
        if (attempts.size() < minAttempts || attempts.size() > maxAttempts) {
            problems.add(attempts.size() + " departure attempts, expected " + minAttempts + " to " + maxAttempts);
        }
        if (!attempts.isEmpty()) {
            double first = (attempts.get(0).start - signalled) / 1e9;
            double last = (attempts.get(attempts.size() - 1).start - signalled) / 1e9;
            double delay = Double.parseDouble(env.get("QUARKUS_SHUTDOWN_DELAY").replace("s", ""));
            if (first < delay - 0.2) {
                problems.add(String.format("the first departure attempt came after %.2fs, before the delay of %.0fs", first, delay));
            }
            if (!requestInFlight && last > delay + 20.5) {
                problems.add(String.format("the last departure attempt came after %.2fs, beyond the 20s cap after the delay", last));
            }
            if (recorded != null && recorded != (attempts.get(attempts.size() - 1).status == 200)) {
                problems.add("the last attempt's status was " + attempts.get(attempts.size() - 1).status);
            }
        }
        String log = Files.readString(work.resolve(name + "-proxy.log"));
        boolean confirmed = log.contains("The controller recorded the departure of proxy");
        if (recorded != null && confirmed != recorded) {
            problems.add("the log " + (confirmed ? "confirms" : "does not confirm") + " the departure; see " + work.resolve(name + "-proxy.log"));
        }
        if (!confirmed && !log.contains("verify this proxy is stopped")) {
            problems.add("an unconfirmed departure does not tell the operator to verify the proxy is stopped");
        }
        var waiting = java.util.regex.Pattern.compile("waiting up to (\\d+) ms of its shutdown timeout").matcher(log);
        double timeout = Double.parseDouble(env.get("QUARKUS_SHUTDOWN_TIMEOUT").replace("s", ""));
        if (!waiting.find()) {
            problems.add("the log does not say how long the departure may wait");
        } else if (!requestInFlight && (Long.parseLong(waiting.group(1)) > Math.min(20, timeout) * 1000 || Long.parseLong(waiting.group(1)) < Math.min(20, timeout) * 1000 - 600)) {
            problems.add("the departure was given " + waiting.group(1) + " ms, expected the timeout up to 20s, as the delay and the idle wait are spent");
        }
        proxy.destroyForcibly();
        return problems;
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
