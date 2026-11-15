// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.TIMEOUT;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The multi-node race spike (R-SPK-1 … R-SPK-3): two {@code BLUE} nodes in one Keycloak cluster change the same user or
 * session at the same moment, and after the queue has drained, the spike compares each touched user and session on
 * {@code BLUE} and {@code GREEN}.
 * <p>
 * Only the Maven profile {@code spike} runs it. {@code -Dspike.runs} sets the runs per scenario and variant, and
 * {@code -Dspike.guard=true} enables the candidate guard's prototype in the SPI of both {@code BLUE} nodes (R-SPK-5).
 * Each scenario runs its two actions released together by a latch, and again one after the other as a control.
 * The results go to the test output and to {@code target/spike/}.
 */
class MultiNodeRaceSpike {

    private static final Pattern TWO_MEMBERS = Pattern.compile("ISPN000094: Received new cluster view .*\\(2\\)");
    private static final Pattern SEVERAL_MEMBERS = Pattern.compile("ISPN000094: Received new cluster view .*\\([2-9]\\)");

    private static SwitchyardEnvironment environment;
    private static KeycloakNode first;
    private static KeycloakNode second;
    private static String clientSecret;
    private static boolean guard;

    @BeforeAll
    static void start() {
        guard = Boolean.getBoolean("spike.guard");
        Map<String, String> blueEnv = guard ? Map.of("JAVA_OPTS_APPEND", "-Dswitchyard.spike.guard=true") : Map.of();
        environment = SwitchyardEnvironment.startForSpike(blueEnv);
        first = environment.blueNode();
        second = environment.startSecondBlueNode();
        Await.until(TIMEOUT, "both BLUE nodes form one cluster", () -> TWO_MEMBERS.matcher(second.logs()).find());
        environment.cloneBlueDatabase();
        environment.startGreen();
        clientSecret = environment.secrets().clientSecret();
        awaitNoBacklog();
    }

    @AfterAll
    static void stop() {
        if (environment != null) {
            environment.close();
        }
    }

    /** One user or session that a run touched, and the actions of the run. */
    private record Run(String userId, Runnable onFirst, Runnable onSecond) {
    }

    private interface Scenario {
        Run prepare();
    }

    @Test
    void concurrentChangesOnTwoNodesOfOneCluster() {
        int runs = Integer.getInteger("spike.runs", 20);
        Map<String, Scenario> scenarios = new LinkedHashMap<>();
        scenarios.put("profile update on both nodes", this::profileOnBoth);
        scenarios.put("password change on one node, profile update on the other", this::passwordAndProfile);
        scenarios.put("refresh of one session on both nodes", this::refreshOnBoth);
        scenarios.put("logout on one node, refresh on the other", this::logoutAndRefresh);

        StringBuilder report = new StringBuilder();
        report.append("Multi-node race spike: Keycloak ").append(E2eSettings.load().keycloakLatestVersion())
                .append(", ").append(runs).append(" runs per scenario and variant, guard ").append(guard ? "on" : "off").append('\n');
        for (Map.Entry<String, Scenario> scenario : scenarios.entrySet()) {
            for (boolean concurrent : new boolean[] {true, false}) {
                report.append(run(scenario.getKey(), scenario.getValue(), runs, concurrent));
            }
        }
        System.out.println(report);
        write(report.toString());
        assertEquals("BLUE", environment.proxy().status().get("mode").asText());
        assertFalse(SEVERAL_MEMBERS.matcher(environment.greenNode().logs()).find(), "GREEN joined BLUE's Infinispan cluster");
    }

    private String run(String name, Scenario scenario, int runs, boolean concurrent) {
        long failedBefore = failed();
        List<String> users = new ArrayList<>();
        Map<String, Integer> outcomes = new TreeMap<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < runs; i++) {
                Run run = scenario.prepare();
                users.add(run.userId());
                if (concurrent) {
                    CountDownLatch latch = new CountDownLatch(1);
                    Future<String> a = executor.submit(() -> outcome(latch, run.onFirst()));
                    Future<String> b = executor.submit(() -> outcome(latch, run.onSecond()));
                    latch.countDown();
                    outcomes.merge("first " + a.get() + ", second " + b.get(), 1, Integer::sum);
                } else {
                    outcomes.merge("first " + outcome(null, run.onFirst()) + ", second " + outcome(null, run.onSecond()), 1, Integer::sum);
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException(name, e);
        }
        awaitNoBacklog();

        Map<String, Integer> differences = new TreeMap<>();
        int differing = 0;
        List<String> examples = new ArrayList<>();
        for (String userId : users) {
            Map<String, String> blue = state(first, userId);
            Map<String, String> green = state(environment.greenNode(), userId);
            boolean differs = false;
            for (String key : blue.keySet()) {
                if (!blue.get(key).equals(green.get(key))) {
                    differences.merge(key, 1, Integer::sum);
                    differs = true;
                    if (examples.size() < 3) {
                        examples.add(key + ": BLUE " + blue.get(key) + " / GREEN " + green.get(key));
                    }
                }
            }
            if (differs) {
                differing++;
            }
        }
        StringBuilder out = new StringBuilder("\n").append(name).append(concurrent ? " (concurrent)" : " (sequential)").append('\n');
        out.append("  runs: ").append(runs).append(", runs with differences: ").append(differing)
                .append(", failed batches: ").append(failed() - failedBefore).append('\n');
        out.append("  differences by kind: ").append(differences.isEmpty() ? "none" : differences).append('\n');
        out.append("  outcomes: ").append(outcomes).append('\n');
        examples.forEach(example -> out.append("  example: ").append(example).append('\n'));
        return out.toString();
    }

    private static String outcome(CountDownLatch latch, Runnable action) throws InterruptedException {
        if (latch != null) {
            latch.await();
        }
        try {
            action.run();
            return "ok";
        } catch (RuntimeException e) {
            String message = String.valueOf(e.getMessage());
            return "error " + message.substring(0, Math.min(40, message.length()));
        }
    }

    private Run profileOnBoth() {
        String userId = createUser().id();
        String path = REALM_PATH + "/users/" + userId;
        ObjectNode onFirst = user(first, path);
        ObjectNode onSecond = user(second, path);
        onFirst.put("firstName", "First-" + UUID.randomUUID());
        onSecond.put("lastName", "Second-" + UUID.randomUUID());
        return new Run(userId, () -> first.admin().put(path, onFirst), () -> second.admin().put(path, onSecond));
    }

    private Run passwordAndProfile() {
        String userId = createUser().id();
        String path = REALM_PATH + "/users/" + userId;
        ObjectNode onSecond = user(second, path);
        onSecond.put("firstName", "Second-" + UUID.randomUUID());
        Map<String, Object> password = Map.of("type", "password", "value", "pw-" + UUID.randomUUID(), "temporary", false);
        return new Run(userId, () -> first.admin().put(path + "/reset-password", password), () -> second.admin().put(path, onSecond));
    }

    private Run refreshOnBoth() {
        SharedEnvironment.TestUser user = createUser();
        String refreshToken = login(user).get("refresh_token").asText();
        return new Run(user.id(), () -> browser(first).refresh(refreshToken, clientSecret), () -> browser(second).refresh(refreshToken, clientSecret));
    }

    private Run logoutAndRefresh() {
        SharedEnvironment.TestUser user = createUser();
        String refreshToken = login(user).get("refresh_token").asText();
        return new Run(user.id(), () -> browser(first).logout(refreshToken, clientSecret), () -> browser(second).refresh(refreshToken, clientSecret));
    }

    private static SharedEnvironment.TestUser createUser() {
        return SharedEnvironment.createUser(first);
    }

    private static JsonNode login(SharedEnvironment.TestUser user) {
        return browser(first).login(user.username(), user.password(), clientSecret);
    }

    private static Browser browser(KeycloakNode node) {
        return new Browser(environment.publicUrl(), node.baseUrl());
    }

    private static ObjectNode user(KeycloakNode node, String path) {
        ObjectNode user = (ObjectNode) node.admin().get(path);
        user.remove("access");
        return user;
    }

    /**
     * The state of a user that both clusters must agree on: the representation, the credentials, the online sessions with
     * their clients, and separately the sessions' start and last access times.
     */
    private static Map<String, String> state(KeycloakNode node, String userId) {
        AdminClient admin = node.admin();
        String path = REALM_PATH + "/users/" + userId;
        Map<String, String> state = new TreeMap<>();
        JsonNode user = admin.get(path);
        if (user != null) {
            ((ObjectNode) user).remove("access");
        }
        state.put("user", String.valueOf(user));
        state.put("credentials", String.valueOf(admin.get(path + "/credentials")));
        List<String> sessions = new ArrayList<>();
        List<String> times = new ArrayList<>();
        JsonNode list = admin.get(path + "/sessions");
        if (list != null) {
            list.forEach(session -> {
                sessions.add(session.get("id").asText() + " " + session.path("clients"));
                times.add(session.get("id").asText() + " start " + session.get("start").asLong() + " lastAccess " + session.get("lastAccess").asLong());
            });
        }
        state.put("sessions", sessions.stream().sorted().toList().toString());
        state.put("session times", times.stream().sorted().toList().toString());
        return state;
    }

    private static long failed() {
        return environment.proxy().status().get("targets").get("GREEN").get("failed").asLong();
    }

    private static void awaitNoBacklog() {
        Await.until(TIMEOUT, "no pending or in-flight batches", () -> {
            JsonNode targets = environment.proxy().status().get("targets");
            for (String target : new String[] {"BLUE", "GREEN"}) {
                JsonNode stats = targets.get(target);
                if (!stats.get("ready").asBoolean() || stats.get("pending").asLong() != 0 || stats.get("inFlight").asLong() != 0) {
                    return false;
                }
            }
            return true;
        });
    }

    private static void write(String report) {
        try {
            Path file = Path.of("target", "spike", "multi-node-race-guard-" + (guard ? "on" : "off") + ".txt");
            Files.createDirectories(file.getParent());
            Files.writeString(file, report);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
