// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.quarkus.arc.Arc;
import io.quarkus.runtime.ShutdownDelayInitiatedEvent;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.RequestOptions;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.keycloak.switchyard.proxy.state.ControllerProtocol;
import org.keycloak.switchyard.proxy.state.ProxyMembership;

/**
 * The controller's lifecycle at shutdown, on its real listener over HTTP/1.1 and HTTP/2 (R-PRX-145, R-PRX-151): the shutdown wakes the held polls and the polls that race it with the
 * desired state and the signal, and the requests that follow are processed normally while the listener accepts them.
 * The shutdown never ends within one application, so the tests run in order and share it.
 */
@QuarkusTest
@TestProfile(ControllerShutdownLifecycleTest.OwnApplication.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ControllerShutdownLifecycleTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SECRET = "Bearer test-secret-at-least-32-bytes-long";
    private static final long PROMPT_MILLIS = 3_000;

    /** A profile of its own gives the tests an application that no other test class shares, as the shutdown signal cannot be undone. */
    public static class OwnApplication implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("switchyard.delivery.poll-interval", "1h");
        }
    }

    private record Answer(int status, HttpVersion version, String body, long millis) {
        JsonNode json() {
            try {
                return MAPPER.readTree(body);
            } catch (java.io.IOException e) {
                throw new IllegalStateException(body, e);
            }
        }
    }

    private record Member(String instance, long counter, long session) {
    }

    @ConfigProperty(name = "quarkus.http.test-port")
    int controllerPort;

    @Inject
    Vertx vertx;

    @Inject
    ProxyMembership membership;

    @Inject
    ControllerShutdown shutdown;

    private final List<HttpClient> clients = new ArrayList<>();
    private static long version;

    private HttpClient client(HttpVersion protocol) {
        HttpClient client = vertx.createHttpClient(new HttpClientOptions().setDefaultHost("localhost").setDefaultPort(controllerPort).setProtocolVersion(protocol)
                .setHttp2ClearTextUpgrade(false));
        clients.add(client);
        return client;
    }

    private CompletableFuture<Answer> post(HttpClient client, String path, String authorization, String body) {
        long start = System.nanoTime();
        RequestOptions options = new RequestOptions().setMethod(HttpMethod.POST).setURI(path);
        return client.request(options).compose(request -> {
            request.putHeader("Content-Type", "application/json");
            if (authorization != null) {
                request.putHeader("Authorization", authorization);
            }
            return request.send(Buffer.buffer(body));
        }).compose(response -> response.body().map(buffer -> new Answer(response.statusCode(), response.version(), buffer.toString(),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)))).toCompletionStage().toCompletableFuture();
    }

    private Member join(String prefix) {
        String instance = prefix + "-" + System.nanoTime();
        long counter = membership.issueCounter(instance, "a", 0).value();
        assertTrue(membership.register(instance, "a", counter).ok());
        return new Member(instance, counter, membership.openSession(instance, "a").value());
    }

    private static String poll(Member member, Long appliedVersion, long sample, long inFlight) {
        ObjectNode body = MAPPER.createObjectNode().put("instanceId", member.instance()).put("incarnationId", "a").put("session", member.session())
                .put("sampleCounter", sample);
        if (appliedVersion != null) {
            body.put("appliedVersion", appliedVersion);
            body.putObject("applied").put("mode", "BLUE").put("frozen", false).put("rulesHash", "0".repeat(64)).put("rules", "");
        }
        body.putObject("inFlight").put("BLUE", inFlight);
        return body.toString();
    }

    private Answer firstPoll(HttpClient client, Member member) throws Exception {
        Answer first = post(client, ControllerProtocol.POLL_PATH, SECRET, poll(member, null, 1, 0)).get(5, TimeUnit.SECONDS);
        assertEquals(200, first.status(), first.body());
        version = first.json().path("version").asLong();
        return first;
    }

    private void assertDesiredStateAndSignal(Answer answer, boolean shuttingDown) {
        assertEquals(200, answer.status(), answer.body());
        JsonNode state = answer.json();
        assertEquals(version, state.path("version").asLong());
        assertEquals("BLUE", state.path("mode").asText());
        assertTrue(state.path("controllerVersion").isTextual());
        assertTrue(state.path("closing").isBoolean());
        assertTrue(state.path("frozen").isBoolean());
        assertEquals(shuttingDown, state.path("controllerShuttingDown").asBoolean(), answer.body());
        assertTrue(state.path("controllerShuttingDown").isBoolean());
    }

    @Test
    @Order(1)
    void beforeTheShutdownAnUnchangedPollIsHeldWithoutTheSignalAndADisconnectReleasesIt() throws Exception {
        for (HttpVersion protocol : List.of(HttpVersion.HTTP_1_1, HttpVersion.HTTP_2)) {
            HttpClient client = client(protocol);
            Member member = join("before");
            Answer first = firstPoll(client, member);
            assertEquals(protocol, first.version());
            assertDesiredStateAndSignal(first, false);

            CompletableFuture<Answer> held = post(client, ControllerProtocol.POLL_PATH, SECRET, poll(member, version, 2, 1));
            Awaitility.await().atMost(5, TimeUnit.SECONDS).until(() -> shutdown.pending() == 1);
            assertThrows(TimeoutException.class, () -> held.get(1, TimeUnit.SECONDS), "the poll waits for a new version");

            clients.remove(client);
            client.close();
            Awaitility.await().atMost(5, TimeUnit.SECONDS).until(() -> shutdown.pending() == 0);
        }
    }

    @Test
    @Order(2)
    void theShutdownWakesHeldPollsAndAnswersTheOnesThatRaceItWithTheStateAndTheSignalWithoutLosingTheirReports() throws Exception {
        List<HttpVersion> protocols = List.of(HttpVersion.HTTP_1_1, HttpVersion.HTTP_2);
        List<Member> held = new ArrayList<>();
        List<CompletableFuture<Answer>> answers = new ArrayList<>();
        for (HttpVersion protocol : protocols) {
            HttpClient client = client(protocol);
            Member member = join("held");
            firstPoll(client, member);
            held.add(member);
            answers.add(post(client, ControllerProtocol.POLL_PATH, SECRET, poll(member, version, 2, 3)));
        }
        Awaitility.await().atMost(5, TimeUnit.SECONDS).until(() -> shutdown.pending() == 2);
        for (var answer : answers) {
            assertFalse(answer.isDone());
        }

        int racing = 24;
        CountDownLatch go = new CountDownLatch(1);
        List<Member> racers = new ArrayList<>();
        List<CompletableFuture<Answer>> raced = new ArrayList<>();
        List<HttpClient> racingClients = List.of(client(HttpVersion.HTTP_1_1), client(HttpVersion.HTTP_2));
        for (int i = 0; i < racing; i++) {
            Member member = join("race");
            racers.add(member);
            HttpClient client = racingClients.get(i % 2);
            raced.add(CompletableFuture.supplyAsync(() -> {
                try {
                    go.await();
                    return post(client, ControllerProtocol.POLL_PATH, SECRET, poll(member, version, 2, 5)).get(15, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }));
        }
        go.countDown();
        // the polls and the signal run at the same moment, whichever arrives first
        Thread.sleep(2);
        long start = System.nanoTime();
        Arc.container().beanManager().getEvent().select(ShutdownDelayInitiatedEvent.class).fire(new ShutdownDelayInitiatedEvent());

        for (var answer : answers) {
            Answer a = answer.get(PROMPT_MILLIS, TimeUnit.MILLISECONDS);
            assertDesiredStateAndSignal(a, true);
        }
        for (var answer : raced) {
            Answer a = answer.get(PROMPT_MILLIS, TimeUnit.MILLISECONDS);
            assertDesiredStateAndSignal(a, true);
        }
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < PROMPT_MILLIS, "far below the poll's normal wait of ten seconds");
        assertEquals(0, shutdown.pending());

        for (Member member : held) {
            var sample = membership.latestSample(member.instance());
            assertNotNull(sample, member.instance());
            assertEquals(3L, sample.inFlight().get("BLUE"));
            assertEquals(version, sample.appliedVersion());
        }
        for (Member member : racers) {
            var sample = membership.latestSample(member.instance());
            assertNotNull(sample, member.instance());
            assertEquals(5L, sample.inFlight().get("BLUE"));
        }
    }

    @Test
    @Order(3)
    void afterTheShutdownStartsNewPollsAreAnsweredAtOnceAndOtherRequestsAreProcessedNormally() throws Exception {
        assertTrue(shutdown.stopping());
        for (HttpVersion protocol : List.of(HttpVersion.HTTP_1_1, HttpVersion.HTTP_2)) {
            HttpClient client = client(protocol);
            Member member = join("after");
            Answer unchanged = post(client, ControllerProtocol.POLL_PATH, SECRET, poll(member, version, 1, 4)).get(PROMPT_MILLIS, TimeUnit.MILLISECONDS);
            assertEquals(protocol, unchanged.version());
            assertDesiredStateAndSignal(unchanged, true);
            assertTrue(unchanged.millis() < 2_000, "the poll is not held, as an unchanged poll normally is: " + unchanged.millis() + " ms");
            var sample = membership.latestSample(member.instance());
            assertEquals(4L, sample.inFlight().get("BLUE"));
            assertEquals(version, sample.appliedVersion());

            Answer newcomer = post(client, ControllerProtocol.POLL_PATH, SECRET, poll(member, null, 2, 0)).get(PROMPT_MILLIS, TimeUnit.MILLISECONDS);
            assertDesiredStateAndSignal(newcomer, true);

            assertEquals(401, post(client, ControllerProtocol.POLL_PATH, null, poll(member, version, 3, 0)).get(5, TimeUnit.SECONDS).status());
            assertEquals(400, post(client, ControllerProtocol.POLL_PATH, SECRET, "{}").get(5, TimeUnit.SECONDS).status());
            Answer stale = post(client, ControllerProtocol.POLL_PATH, SECRET, poll(member, version, 1, 0)).get(5, TimeUnit.SECONDS);
            assertEquals(409, stale.status(), "the reports keep their ordering checks");

            Member leaving = join("leaving");
            Answer departure = post(client, ControllerProtocol.DEPART_PATH, SECRET,
                    "{\"instanceId\":\"" + leaving.instance() + "\",\"incarnationId\":\"a\",\"registrationCounter\":" + leaving.counter() + "}").get(5, TimeUnit.SECONDS);
            assertEquals(200, departure.status(), departure.body());
            assertEquals("OK", departure.json().path("outcome").asText());
            assertEquals(409, post(client, ControllerProtocol.POLL_PATH, SECRET, poll(leaving, null, 1, 0)).get(5, TimeUnit.SECONDS).status(),
                    "a closed incarnation is refused as before");

            Answer registration = post(client, ControllerProtocol.COUNTER_PATH, SECRET, "{\"instanceId\":\"new-" + System.nanoTime() + "\",\"incarnationId\":\"a\",\"observedRegistration\":0}")
                    .get(5, TimeUnit.SECONDS);
            assertEquals(200, registration.status());
        }
    }

    @AfterEach
    void closeClients() {
        clients.forEach(HttpClient::close);
        clients.clear();
    }
}
