// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeoutException;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.SimpleFormatter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.freeze.ProxyRules;
import org.keycloak.switchyard.proxy.freeze.WriteRules;
import org.keycloak.switchyard.proxy.state.ControllerClient.Phase;
import org.keycloak.switchyard.proxy.state.ProxyMembership.Outcome;
import org.keycloak.switchyard.proxy.state.ProxyMembership.Result;

// R-PRX-116 to R-PRX-123, R-PRX-131, plan "Desired state, rules and long polling"
class ControllerClientTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-02T03:04:05Z"), ZoneOffset.UTC);
    private static final String VERSION = "1.2.3";
    private static final Duration BUDGET = Duration.ofSeconds(20);
    private static final String RULES_ONE = "rules:\n  - path: /realms/{realm}/one\n    category: frozen\n";
    private static final String RULES_FOUR = "rules:\n  - path: /realms/{realm}/four\n    category: frozen\n";

    private static String hash(String rules) {
        return WriteRules.parse(rules.getBytes(java.nio.charset.StandardCharsets.UTF_8), false).sha256();
    }

    /** A call that the proxy sent and that the test answers when it chooses. */
    private final class Pending implements ControllerClient.Operation {
        boolean cancelled;
        boolean slowCancel = slowCancels;
        CompletionStage<ControllerClient.Reply> stage;
        final String path;
        final JsonNode body;
        final CompletableFuture<ControllerClient.Reply> future = new CompletableFuture<>();
        final Duration responseTimeout;
        final Duration connectTimeout;

        @Override
        public CompletionStage<ControllerClient.Reply> result() {
            return stage;
        }

        @Override
        public void cancel() {
            cancelled = true;
            nanos += cancelCost.toNanos();
            if (!slowCancel) {
                future.completeExceptionally(new java.util.concurrent.CancellationException());
            }
        }

        Pending(String path, String body, Duration connectTimeout, Duration responseTimeout) {
            this.path = path;
            this.connectTimeout = connectTimeout;
            this.responseTimeout = responseTimeout;
            try {
                this.body = MAPPER.readTree(body);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private final List<LogRecord> records = new ArrayList<>();
    private final Handler handler = new Handler() {
        @Override
        public void publish(LogRecord record) {
            records.add(record);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    @BeforeEach
    void captureLogs() {
        java.util.logging.Logger.getLogger(ControllerClient.class.getName()).addHandler(handler);
        java.util.logging.Logger.getLogger(ProxyMembership.class.getName()).addHandler(handler);
    }

    @AfterEach
    void stopCapturingLogs() {
        java.util.logging.Logger.getLogger(ControllerClient.class.getName()).removeHandler(handler);
        java.util.logging.Logger.getLogger(ProxyMembership.class.getName()).removeHandler(handler);
    }

    private List<String> logged(Level level) {
        return records.stream().filter(r -> r.getLevel().equals(level)).map(r -> new SimpleFormatter().formatMessage(r)).toList();
    }

    private final List<Pending> calls = new ArrayList<>();
    private final List<Pending> open = new ArrayList<>();
    private final List<Long> snapshotVersionAtSend = new ArrayList<>();
    private int maxPolls;
    private boolean slowCancels;
    private Duration cancelCost = Duration.ZERO;
    private int warningResets;
    private long nanos = 1_000;
    private double jitter = 0.5;
    private ControllerClient client;

    private record Task(long due, Runnable run, boolean[] cancelled) {
    }

    private final List<Task> tasks = new ArrayList<>();

    private final InMemoryStateStore store = new InMemoryStateStore(Mode.BLUE, CLOCK);
    private ProxyMembership membership = new ProxyMembership(store);
    private DesiredStateJson desired = new DesiredStateJson();

    /** The desired state that the stubbed controller answers. */
    private final class DesiredStateJson {
        long version = 1;
        String controllerVersion = VERSION;
        String mode = "BLUE";
        boolean closing;
        boolean frozen;
        Long drainMs;
        String hash;
        String rules;
        long rulesRevision;
        boolean shuttingDown;

        String capture = "SLEEPING";

        String json() {
            ObjectNode n = MAPPER.createObjectNode().put("version", version).put("controllerVersion", controllerVersion).put("mode", mode)
                    .put("closing", closing).put("frozen", frozen).put("rulesRevision", rulesRevision)
                    .put("controllerShuttingDown", shuttingDown);
            if (capture != null) {
                n.put("captureState", capture);
            }
            if (drainMs != null) {
                n.put("remainingDrainMs", drainMs);
            }
            if (hash != null) {
                n.put("rulesHash", hash).put("rules", rules);
            }
            return n.toString();
        }
    }

    private ControllerClient newClient(String instance, String incarnation, Map<String, Long> counts) {
        LocalAdmission admission = new LocalAdmission(() -> nanos);
        counts.forEach((target, n) -> {
            for (long i = 0; i < n; i++) {
                admission.admit(() -> target, t -> org.keycloak.switchyard.common.ClusterName.valueOf(t));
            }
        });
        ControllerClient.Transport transport = (path, body, connect, response) -> {
            Pending p = new Pending(path, body, connect, response);
            calls.add(p);
            open.add(p);
            if (path.equals(ControllerProtocol.POLL_PATH)) {
                snapshotVersionAtSend.add(client.snapshot() == null ? 0L : client.snapshot().version());
            }
            maxPolls = Math.max(maxPolls, (int) open.stream().filter(o -> o.path.equals(ControllerProtocol.POLL_PATH)).count());
            p.stage = p.future.whenComplete((r, e) -> open.remove(p));
            return p;
        };
        ControllerClient.Scheduler scheduler = (delay, run) -> {
            boolean[] cancelled = new boolean[1];
            tasks.add(new Task(nanos + delay.toNanos(), run, cancelled));
            return () -> cancelled[0] = true;
        };
        return new ControllerClient(instance, incarnation, VERSION, transport, scheduler, () -> jitter, ControllerClient.Timing.DEFAULT,
                admission, ProxyRules::prepare, (old, next) -> ProxyRules.resetForReload(old, next, () -> warningResets++));
    }

    private void advance(Duration d) {
        long until = nanos + d.toNanos();
        while (true) {
            Task next = tasks.stream().filter(t -> !t.cancelled()[0] && t.due() <= until).min((a, b) -> Long.compare(a.due(), b.due())).orElse(null);
            if (next == null) {
                break;
            }
            nanos = Math.max(nanos, next.due());
            tasks.remove(next);
            next.run().run();
        }
        nanos = until;
    }

    /** Advances in small steps until the client has a call open again. */
    private void untilCallOpen() {
        for (int i = 0; i < 400 && open.isEmpty(); i++) {
            advance(Duration.ofMillis(100));
        }
        assertFalse(open.isEmpty(), "the client did not retry");
    }

    private Pending last() {
        return calls.get(calls.size() - 1);
    }

    private Pending lastOpen(String path) {
        for (int i = open.size() - 1; i >= 0; i--) {
            if (open.get(i).path.equals(path)) {
                return open.get(i);
            }
        }
        throw new AssertionError("no open call to " + path + " among " + open.stream().map(o -> o.path).toList());
    }

    private void reply(Pending p, int status, String body) {
        p.future.complete(new ControllerClient.Reply(status, body));
    }

    /** Answers like the controller would, using the real membership. */
    private void serve(Pending p) {
        String instance = p.body.path("instanceId").asText();
        String incarnation = p.body.path("incarnationId").asText();
        Result r;
        switch (p.path) {
            case ControllerProtocol.COUNTER_PATH -> r = membership.issueCounter(instance, incarnation, p.body.path("observedRegistration").asLong());
            case ControllerProtocol.REGISTER_PATH -> r = membership.register(instance, incarnation, p.body.path("counter").asLong());
            case ControllerProtocol.SESSION_PATH -> r = membership.openSession(instance, incarnation);
            case ControllerProtocol.DEPART_PATH -> r = membership.depart(instance, incarnation, p.body.path("registrationCounter").asLong());
            case ControllerProtocol.POLL_PATH -> {
                Map<String, Long> counts = new java.util.HashMap<>();
                p.body.path("inFlight").fields().forEachRemaining(e -> counts.put(e.getKey(), e.getValue().asLong()));
                r = membership.report(instance, incarnation, p.body.path("session").asLong(), p.body.path("sampleCounter").asLong(),
                        p.body.path("appliedVersion").isNull() ? null : Long.valueOf(p.body.path("appliedVersion").asLong()), AppliedState.fromJson(p.body.path("applied")), counts);
                if (r.ok()) {
                    reply(p, 200, desired.json());
                    return;
                }
            }
            default -> throw new AssertionError(p.path);
        }
        reply(p, ControllerProtocol.status(r), ControllerProtocol.body(r));
    }

    private void publish(long version) {
        desired.version = version;
        var c = store.current().controller();
        store.compareAndSetController(c, new ControllerState(version, null, null, c.counterHighWater(), c.sessionHighWater(), c.members()));
    }

    /** Runs the registration steps and answers the first poll, leaving the next poll open. */
    private void joinAndFirstPoll() {
        client.start();
        for (String path : List.of(ControllerProtocol.COUNTER_PATH, ControllerProtocol.REGISTER_PATH, ControllerProtocol.SESSION_PATH,
                ControllerProtocol.POLL_PATH)) {
            assertEquals(path, last().path);
            serve(last());
        }
        assertEquals(ControllerProtocol.POLL_PATH, last().path);
    }

    @Test
    void aProxyIsReadyOnlyAfterItsFirstConfigurationAndThenAcknowledgesIt() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of("BLUE", 2L));
        client.start();
        assertFalse(client.ready());
        serve(last());
        assertEquals(Phase.REGISTER, client.phase());
        serve(last());
        serve(last());
        assertEquals(ControllerProtocol.POLL_PATH, last().path);
        assertFalse(client.ready());
        assertTrue(last().body.path("appliedVersion").isNull());
        assertFalse(membership.acknowledged(1));

        serve(last());
        assertTrue(client.ready());
        assertTrue(client.connected());
        assertEquals(1, client.snapshot().version());
        assertEquals(1, last().body.path("appliedVersion").asLong());
        assertEquals(2, last().body.path("inFlight").path("BLUE").asLong());
        serve(last());
        assertTrue(membership.acknowledged(1));
        assertEquals(new ProxyMembership.Sample(2, 1L, new AppliedState(Mode.BLUE, false, null, null), Map.of("BLUE", 2L, "GREEN", 0L)), membership.latestSample("pod-1"));
        assertEquals(1, maxPolls);
    }

    @Test
    void aVersionIsAcknowledgedOnlyAfterItsSnapshotIsInstalled() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        publish(2);
        Pending poll = last();
        serve(poll);

        assertEquals(2, client.snapshot().version());
        assertEquals(List.of(0L, 1L, 2L), snapshotVersionAtSend);
        assertFalse(membership.acknowledged(2));
        serve(last());
        assertTrue(membership.acknowledged(2));
    }

    @Test
    void aConfigurationThatBecameStaleBeforeReadinessIsNotCountedAsTheNewerOne() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        client.start();
        serve(last());
        serve(last());
        serve(last());
        serve(last());
        publish(2);

        assertEquals(1, client.snapshot().version());
        assertEquals(1, last().body.path("appliedVersion").asLong());
        serve(last());
        assertFalse(membership.acknowledged(2));
        assertEquals(List.of("pod-1"), membership.unacknowledged(2));
        assertEquals(2, client.snapshot().version());
        serve(last());
        assertTrue(membership.acknowledged(2));
    }

    @Test
    void anIdlePollWithoutANewVersionIsNoFailureAndRefreshesTheDrainTime() {
        publish(1);
        desired.mode = "DRAINING_TO_GREEN";
        desired.drainMs = 30_000L;
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        assertEquals(Duration.ofSeconds(30), client.snapshot().remainingDrain(nanos));
        Pending poll = last();
        assertEquals(Duration.ofSeconds(15), poll.responseTimeout);
        assertEquals(Duration.ofSeconds(1), poll.connectTimeout);

        advance(Duration.ofSeconds(10));
        assertEquals(Duration.ofSeconds(20), client.snapshot().remainingDrain(nanos));
        desired.drainMs = 20_000L;
        serve(poll);

        assertTrue(client.connected());
        assertEquals(1, client.snapshot().version());
        assertEquals(Duration.ofSeconds(20), client.snapshot().remainingDrain(nanos));
        advance(Duration.ofSeconds(5));
        assertEquals(Duration.ofSeconds(15), client.snapshot().remainingDrain(nanos));
        assertEquals(3, calls.stream().filter(c -> c.path.equals(ControllerProtocol.POLL_PATH)).count());
    }

    @Test
    void anExpiredCountdownIsExtendedByALaterUpdateAndKeepsExpiringWhileIsolated() {
        publish(1);
        desired.mode = "DRAINING_TO_GREEN";
        desired.drainMs = 5_000L;
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        Pending poll = last();

        advance(Duration.ofSeconds(6));
        assertTrue(client.snapshot().drainExpired(nanos));
        assertEquals(Duration.ZERO, client.snapshot().remainingDrain(nanos));

        desired.drainMs = 8_000L;
        serve(poll);
        assertFalse(client.snapshot().drainExpired(nanos));
        assertEquals(Duration.ofSeconds(8), client.snapshot().remainingDrain(nanos));
    }

    @Test
    void aPollTimeoutIsAFailureAndItsLateReplyIsIgnored() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        Pending slow = last();
        int before = calls.size();

        advance(Duration.ofSeconds(14));
        assertEquals(before, calls.size());
        assertTrue(client.connected());
        advance(Duration.ofSeconds(1));
        assertFalse(client.connected());
        assertTrue(client.isolated());

        publish(7);
        serve(slow);
        assertEquals(1, client.snapshot().version());
        assertEquals(before, calls.size());

        advance(Duration.ofSeconds(1));
        assertEquals(before + 1, calls.size());
        assertEquals(ControllerProtocol.POLL_PATH, last().path);
        serve(last());
        assertEquals(7, client.snapshot().version());
        assertTrue(client.connected());
    }

    @Test
    void theHoldBypassBeginsWithAFailedPollOrAHoldCallAndEndsOnlyWhenAPollIsApplied() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        assertFalse(client.holdBypassed());

        reply(last(), 500, "");
        assertTrue(client.holdBypassed());
        advance(Duration.ofSeconds(1));
        assertTrue(client.holdBypassed(), "a retry that has not been answered does not end the bypass");
        serve(last());
        assertFalse(client.holdBypassed());

        long staleCall = client.recoveries();
        serve(last());
        client.controllerUnreachable(staleCall);
        assertFalse(client.holdBypassed(), "a call that began before an applied poll proves nothing about the controller now");

        client.controllerUnreachable(client.recoveries());
        assertTrue(client.holdBypassed());
        serve(last());
        assertFalse(client.holdBypassed());
    }

    @Test
    void aPollCarriesTheAppliedSnapshotAndTheRulesTextOnlyWhileTheControllerLacksIt() {
        publish(1);
        desired.hash = hash(RULES_ONE);
        desired.rules = RULES_ONE;
        client = newClient("pod-1", "inc-1", Map.of());
        client.start();
        for (int i = 0; i < 3; i++) {
            serve(last());
        }
        assertEquals(ControllerProtocol.POLL_PATH, last().path);
        assertTrue(last().body.path("applied").isNull(), "nothing applied is sent as such, not as an empty state");
        assertTrue(last().body.path("appliedVersion").isNull());
        assertNull(membership.appliedState("pod-1"));

        serve(last());
        var first = last().body.path("applied");
        assertEquals("BLUE", first.path("mode").asText());
        assertFalse(first.path("frozen").asBoolean());
        assertEquals(hash(RULES_ONE), first.path("rulesHash").asText());
        assertEquals(RULES_ONE, first.path("rules").asText());

        serve(last());
        assertEquals(new AppliedState(Mode.BLUE, false, hash(RULES_ONE), RULES_ONE), membership.appliedState("pod-1"));
        assertFalse(last().body.path("applied").has("rules"), "the controller has the text of this hash");
        assertEquals(hash(RULES_ONE), last().body.path("applied").path("rulesHash").asText());

        publish(2);
        desired.frozen = true;
        desired.hash = hash(RULES_FOUR);
        desired.rules = RULES_FOUR;
        serve(last());
        assertTrue(last().body.path("applied").path("frozen").asBoolean());
        assertEquals(RULES_FOUR, last().body.path("applied").path("rules").asText(), "a changed hash sends its text");
        serve(last());
        assertEquals(new AppliedState(Mode.BLUE, true, hash(RULES_FOUR), RULES_FOUR), membership.appliedState("pod-1"));
    }

    @Test
    void theRulesTextOfTheLargestDocumentFitsThePollBodyLimitAfterEscapingAndALargerOneIsNeverSent() throws Exception {
        String largest = "\u0001".repeat(ControllerProtocol.MAX_RULES_BYTES);
        var state = new AppliedState(Mode.BLUE, true, hash(RULES_ONE), largest);
        String body = MAPPER.createObjectNode().put("session", Long.MAX_VALUE).put("sampleCounter", Long.MAX_VALUE).put("appliedVersion", Long.MAX_VALUE)
                .set("applied", ControllerClient.appliedNode(state, null)).toString();
        int bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        assertTrue(bytes > 6 * ControllerProtocol.MAX_RULES_BYTES, "every byte escapes to six characters");
        assertTrue(bytes <= ControllerProtocol.MAX_POLL_BODY_BYTES, bytes + " bytes");
        assertEquals(state, AppliedState.fromJson(MAPPER.readTree(body).path("applied")));

        var tooLarge = new AppliedState(Mode.BLUE, true, hash(RULES_ONE), "a".repeat(ControllerProtocol.MAX_RULES_BYTES + 1));
        var sent = ControllerClient.appliedNode(tooLarge, null);
        assertFalse(sent.has("rules"), "only the hash describes it");
        assertEquals(hash(RULES_ONE), sent.path("rulesHash").asText());
        var multibyte = new AppliedState(Mode.BLUE, true, hash(RULES_ONE), "\u00e4".repeat(ControllerProtocol.MAX_RULES_BYTES / 2 + 1));
        assertFalse(ControllerClient.appliedNode(multibyte, null).has("rules"), "the limit counts UTF-8 bytes");

        assertThrows(IllegalArgumentException.class, () -> AppliedState.fromJson(MAPPER.readTree(
                MAPPER.createObjectNode().put("mode", "BLUE").put("frozen", true).put("rulesHash", "h").put("rules", "a".repeat(ControllerProtocol.MAX_RULES_BYTES + 1)).toString())));
        assertThrows(IllegalArgumentException.class, () -> AppliedState.fromJson(MAPPER.readTree(
                MAPPER.createObjectNode().put("mode", "BLUE").put("frozen", true).put("rulesHash", "h".repeat(129)).toString())));
        assertEquals(ControllerProtocol.MAX_RULES_BYTES, AppliedState.fromJson(MAPPER.readTree(
                MAPPER.createObjectNode().put("mode", "BLUE").put("frozen", true).put("rulesHash", "h").put("rules", "a".repeat(ControllerProtocol.MAX_RULES_BYTES)).toString()))
                .rules().length());
    }

    @Test
    void anEstablishedProxyKeepsItsSnapshotAndRulesWhileIsolatedAndAppliesTheCurrentStateOnReconnect() {
        publish(1);
        desired.hash = hash(RULES_ONE);
        desired.rules = RULES_ONE;
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        ProxySnapshot established = client.snapshot();
        assertEquals(RULES_ONE, established.rules());

        last().future.completeExceptionally(new java.net.ConnectException("down"));
        assertTrue(client.isolated());
        for (int i = 0; i < 6; i++) {
            advance(Duration.ofSeconds(10));
            lastOpen(ControllerProtocol.POLL_PATH).future.completeExceptionally(new java.io.IOException("down"));
        }
        assertSame(established, client.snapshot());
        assertTrue(client.ready());

        publish(4);
        desired.hash = hash(RULES_FOUR);
        desired.rules = RULES_FOUR;
        advance(Duration.ofSeconds(10));
        serve(lastOpen(ControllerProtocol.POLL_PATH));
        assertFalse(client.isolated());
        assertEquals(4, client.snapshot().version());
        assertEquals(RULES_FOUR, client.snapshot().rules());
        assertEquals(hash(RULES_FOUR), client.snapshot().rulesHash());
        serve(last());
        assertTrue(membership.acknowledged(4));
    }

    @Test
    void retriesBackOffToTenSecondsOutsideADrainWithJitterAndNeverBeyond() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        jitter = 0.5;
        List<Long> delays = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            delays.add(failPollAndMeasure());
        }
        assertEquals(List.of(1000L, 2000L, 4000L, 8000L, 10000L, 10000L, 10000L), delays);

        jitter = 0;
        assertEquals(8000L, failPollAndMeasure());
        jitter = 0.999999;
        assertEquals(10000L, failPollAndMeasure());
        jitter = 0.5;
        serve(lastOpen(ControllerProtocol.POLL_PATH));
        assertEquals(1000L, failPollAndMeasure());
    }

    @Test
    void retriesRunAboutEverySecondDuringADrainAndItsClosingStep() {
        publish(1);
        desired.mode = "DRAINING_TO_GREEN";
        desired.drainMs = 60_000L;
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        for (int i = 0; i < 4; i++) {
            assertEquals(1000L, failPollAndMeasure());
        }
        jitter = 0;
        assertEquals(800L, failPollAndMeasure());
        jitter = 0.999999;
        assertEquals(1200L, failPollAndMeasure());
        jitter = 0.5;

        desired.mode = "GREEN";
        desired.closing = true;
        publish(2);
        serve(lastOpen(ControllerProtocol.POLL_PATH));
        assertTrue(client.snapshot().closing());
        assertEquals(1000L, failPollAndMeasure());
        assertEquals(1000L, failPollAndMeasure());
    }

    private long failPollAndMeasure() {
        Pending poll = lastOpen(ControllerProtocol.POLL_PATH);
        int before = calls.size();
        poll.future.completeExceptionally(new TimeoutException("down"));
        assertEquals(before, calls.size());
        long millis = 0;
        while (calls.size() == before) {
            advance(Duration.ofMillis(100));
            millis += 100;
            assertTrue(millis <= 20_000, "no retry");
        }
        // The delay is the first tick at which the retry ran, so round to the 100 ms grid used above.
        return Math.round(millis / 100.0) * 100;
    }

    // D-319
    @Test
    void everyPollSamplesTheProxysCountsAnew() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        var held = new java.util.concurrent.atomic.AtomicLong();
        client.counters(() -> ProxyCounters.of(Map.of("BLUE", new ProxyCounters.Target(held.incrementAndGet(), 0, 0)), Map.of(), null, Map.of("POST /a", 3L)));
        joinAndFirstPoll();
        var first = ProxyCounters.fromJson(last().body.path("counters"));
        serve(last());
        var second = ProxyCounters.fromJson(last().body.path("counters"));
        assertTrue(second.targets().get("BLUE").held() > first.targets().get("BLUE").held(), "each poll carries a new sample");
        assertEquals(3L, second.unknown().get("POST /a"));
    }

    @Test
    void aPollWithoutASamplerReportsNoCountsSoNoneAreTakenForZero() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        assertTrue(last().body.path("counters").isMissingNode());
    }

    @Test
    void aReplacedSessionIsReopenedAtOnceAndTheReplyOfTheOldPollIsIgnored() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        Pending old = last();
        long sample = old.body.path("sampleCounter").asLong();
        long oldSession = old.body.path("session").asLong();

        membership.openSession("pod-1", "inc-1");
        publish(2);
        serve(old);
        assertEquals(ControllerProtocol.SESSION_PATH, last().path);
        assertEquals(1, client.snapshot().version());
        serve(last());
        assertEquals(ControllerProtocol.POLL_PATH, last().path);
        assertTrue(last().body.path("session").asLong() > oldSession);
        assertTrue(last().body.path("sampleCounter").asLong() > sample);
        serve(last());
        assertEquals(2, client.snapshot().version());
        assertEquals(1, maxPolls);
    }

    @Test
    void aRestartedControllerThatKeptTheMembershipIssuesANewSessionAndAFreshReportIsNeeded() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        serve(last());
        assertTrue(membership.acknowledged(1));
        Pending pending = last();

        membership = new ProxyMembership(store);
        assertFalse(membership.acknowledged(1));
        serve(pending);
        assertEquals(ControllerProtocol.SESSION_PATH, last().path);
        serve(last());
        serve(last());
        assertTrue(membership.acknowledged(1));
    }

    @Test
    void aControllerThatForgotTheIssuedCounterIsAskedAgain() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        client.start();
        serve(last());
        membership = new ProxyMembership(store);
        serve(last());
        assertEquals(ControllerProtocol.COUNTER_PATH, last().path);
        serve(last());
        serve(last());
        serve(last());
        serve(last());
        assertTrue(client.ready());
        serve(last());
        assertTrue(membership.acknowledged(1));
    }

    @Test
    void aRestartedProcessAdoptsTheCurrentRegistrationAndFencesItsPredecessor() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        Pending oldPoll = last();
        ControllerClient first = client;

        client = newClient("pod-1", "inc-2", Map.of());
        client.start();
        serve(last());
        assertEquals(ControllerProtocol.COUNTER_PATH, last().path);
        serve(last());
        serve(last());
        serve(last());
        serve(last());
        assertTrue(client.ready());
        assertEquals("inc-2", store.current().controller().members().get("pod-1").incarnationId());

        serve(oldPoll);
        assertEquals(Phase.REJECTED, first.phase());
        long sent = this.calls.stream().filter(c -> c.body.path("incarnationId").asText().equals("inc-1")).count();
        advance(Duration.ofMinutes(1));
        assertEquals(sent, this.calls.stream().filter(c -> c.body.path("incarnationId").asText().equals("inc-1")).count());
        assertEquals(1, first.snapshot().version());
    }

    @Test
    void aFencedProxyStopsPollingButKeepsItsSnapshot() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        var m = store.current().controller().members().get("pod-1");
        assertEquals(Outcome.OK, membership.fence("pod-1", "inc-1", m.registrationCounter(), "ops", true).outcome());
        serve(last());
        assertEquals(Phase.REJECTED, client.phase());
        assertEquals(1, client.snapshot().version());
        int before = calls.size();
        advance(Duration.ofMinutes(5));
        assertEquals(before, calls.size());
    }

    @Test
    void aControllerOfAnotherVersionMakesTheProxyAssumeSleepingWithoutAFreeze() {
        publish(3);
        desired.controllerVersion = "9.9.9";
        desired.mode = "GREEN";
        desired.frozen = true;
        desired.hash = "h";
        desired.rules = "rules";
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();

        ProxySnapshot s = client.snapshot();
        assertTrue(s.versionMismatch());
        assertFalse(s.frozen());
        assertFalse(s.closing());
        assertEquals(org.keycloak.switchyard.common.CaptureState.SLEEPING, s.captureState());
        assertNull(s.rules());
        assertEquals(Mode.GREEN, s.mode());
        assertEquals(3, s.version());
        serve(last());
        assertTrue(membership.acknowledged(3));
    }

    @Test
    void aMismatchedControllerThatSendsAnUnknownShapeStillYieldsASleepingSnapshot() {
        client = newClient("pod-1", "inc-1", Map.of());
        client.start();
        serve(last());
        serve(last());
        serve(last());
        reply(last(), 200, "{\"version\":5,\"controllerVersion\":\"2.0.0\",\"mode\":\"CANARY\",\"extra\":[1],\"controllerShuttingDown\":false}");
        assertTrue(client.snapshot().versionMismatch());
        assertEquals(Mode.BLUE, client.snapshot().mode());
        assertEquals(5, client.snapshot().version());
    }

    @Test
    void badAnswersAreFailuresThatKeepTheLastSnapshot() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        ProxySnapshot kept = client.snapshot();

        for (var answer : List.of(new ControllerClient.Reply(401, ""), new ControllerClient.Reply(503, "x"), new ControllerClient.Reply(200, "not json"),
                new ControllerClient.Reply(200, "{\"version\":2,\"controllerVersion\":\"" + VERSION + "\",\"mode\":\"NOPE\"}"),
                new ControllerClient.Reply(409, "{}"))) {
            reply(lastOpen(ControllerProtocol.POLL_PATH), answer.status(), answer.body());
            assertFalse(client.connected());
            assertSame(kept, client.snapshot());
            assertTrue(open.isEmpty());
            advance(Duration.ofSeconds(10));
            assertEquals(1, open.size());
        }
        serve(last());
        assertTrue(client.connected());
    }

    @Test
    void aShutdownMarkedAnswerIsAppliedAtOnceAndAcknowledgedOnlyByThePollAboutFiveSecondsLater() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of("BLUE", 1L));
        joinAndFirstPoll();
        publish(2);
        desired.shuttingDown = true;
        jitter = 0.5;
        int sent = calls.size();
        serve(last());

        assertEquals(2, client.snapshot().version());
        assertTrue(client.connected());
        assertEquals(sent, calls.size(), "no poll follows at once, so nothing acknowledges the state in the answer");
        assertFalse(membership.acknowledged(2));
        advance(Duration.ofMillis(4900));
        assertEquals(sent, calls.size());
        advance(Duration.ofMillis(200));
        assertEquals(sent + 1, calls.size());
        assertEquals(2, last().body.path("appliedVersion").asLong());
        assertEquals(1, last().body.path("inFlight").path("BLUE").asLong());
        desired.shuttingDown = false;
        serve(last());
        assertTrue(membership.acknowledged(2));
        assertEquals(sent + 2, calls.size(), "an answer without the signal is followed by the next poll at once");
    }

    @Test
    void theShutdownPollDelayIsFiveSecondsSpreadByTheRetryJitter() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        desired.shuttingDown = true;
        client.start();
        for (int step = 0; step < 3; step++) {
            serve(last());
        }
        for (double[] sample : new double[][] {{0, 4000}, {0.5, 5000}, {0.999999, 6000}}) {
            jitter = sample[0];
            int sent = calls.size();
            serve(last());
            long waited = 0;
            while (calls.size() == sent && waited < 10_000) {
                advance(Duration.ofMillis(100));
                waited += 100;
            }
            assertEquals(sample[1], waited, 100, "jitter " + sample[0]);
        }
    }

    @Test
    void anEstablishedProxyKeepsServingAfterAShutdownSignalAndUsesTheExistingBackoffWhenTheControllerStaysAway() {
        publish(1);
        desired.hash = hash(RULES_ONE);
        desired.rules = RULES_ONE;
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        desired.shuttingDown = true;
        serve(last());
        ProxySnapshot serving = client.snapshot();
        advance(Duration.ofSeconds(5));
        assertEquals(1, open.size());

        assertEquals(1000L, failPollAndMeasure());
        assertTrue(client.isolated());
        assertSame(serving, client.snapshot());
        assertTrue(client.ready());
        assertEquals(2000L, failPollAndMeasure());
        desired.shuttingDown = false;
        publish(2);
        serve(lastOpen(ControllerProtocol.POLL_PATH));
        assertFalse(client.isolated());
        assertEquals(2, client.snapshot().version());
    }

    @Test
    void aSuccessfulAnswerWithoutAValidShutdownFlagIsAMalformedReplyThatKeepsTheSnapshot() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        ProxySnapshot kept = client.snapshot();
        String ok = desired.json();
        for (String bad : List.of(ok.replace(",\"controllerShuttingDown\":false", ""), ok.replace("\"controllerShuttingDown\":false", "\"controllerShuttingDown\":null"),
                ok.replace("\"controllerShuttingDown\":false", "\"controllerShuttingDown\":\"true\""),
                ok.replace("\"controllerShuttingDown\":false", "\"controllerShuttingDown\":1"))) {
            publish(1);
            reply(lastOpen(ControllerProtocol.POLL_PATH), 200, bad.replace("\"version\":1", "\"version\":7"));
            assertFalse(client.connected(), bad);
            assertSame(kept, client.snapshot());
            assertFalse(membership.acknowledged(7));
            untilCallOpen();
        }
    }

    @Test
    void aThrowingTransportIsAFailureNotACrash() {
        ControllerClient.Scheduler scheduler = (delay, run) -> {
            tasks.add(new Task(nanos + delay.toNanos(), run, new boolean[1]));
            return () -> {
            };
        };
        int[] sent = new int[1];
        client = new ControllerClient("pod-1", "inc-1", VERSION, (p, b, c, r) -> {
            sent[0]++;
            throw new IllegalStateException("boom");
        }, scheduler, () -> 0.5, ControllerClient.Timing.DEFAULT, new LocalAdmission(() -> nanos));
        client.start();
        assertEquals(1, sent[0]);
        advance(Duration.ofSeconds(1));
        assertEquals(2, sent[0]);
        assertEquals(Phase.COUNTER, client.phase());
    }

    @Test
    void aDepartureClosesTheRegistrationAndIsRetriedAFewTimes() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        Pending poll = last();

        CompletableFuture<Boolean> left = client.depart(BUDGET);
        assertSame(left, client.depart(BUDGET));
        assertEquals(ControllerProtocol.DEPART_PATH, last().path);
        serve(poll);
        assertEquals(1, client.snapshot().version());
        serve(last());
        assertTrue(left.join());
        assertEquals(Phase.STOPPED, client.phase());
        assertEquals(ControllerState.MemberState.CLOSED, store.current().controller().members().get("pod-1").state());
        assertEquals(Outcome.CLOSED, membership.issueCounter("pod-1", "inc-1", 0).outcome());
    }

    private int departures() {
        return (int) calls.stream().filter(c -> c.path.equals(ControllerProtocol.DEPART_PATH)).count();
    }

    private void failDeparture(Pending p) {
        p.future.completeExceptionally(new java.io.IOException("down"));
    }

    @Test
    void aDepartureRetriesUntilTheControllerIsAvailableAgainWithinItsBudget() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        CompletableFuture<Boolean> left = client.depart(BUDGET);
        for (int attempt = 0; attempt < 6; attempt++) {
            assertEquals(ControllerProtocol.DEPART_PATH, last().path);
            failDeparture(last());
            assertFalse(left.isDone());
            untilCallOpen();
        }
        assertEquals(7, departures(), "more attempts than the former fixed three");
        serve(last());
        assertTrue(left.join());
        assertEquals(ControllerState.MemberState.CLOSED, store.current().controller().members().get("pod-1").state());
        int before = calls.size();
        advance(Duration.ofMinutes(1));
        assertEquals(before, calls.size());
    }

    @Test
    void aDepartureThatNeverSucceedsEndsAtItsBudgetAndKeepsTheMember() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        long start = nanos;
        CompletableFuture<Boolean> left = client.depart(Duration.ofSeconds(8));
        while (!left.isDone()) {
            if (open.isEmpty()) {
                advance(Duration.ofMillis(100));
            } else {
                failDeparture(last());
            }
            assertTrue(nanos - start <= Duration.ofSeconds(8).toNanos(), "no wait beyond the budget");
        }
        assertFalse(left.join());
        assertEquals(Duration.ofSeconds(8).toNanos(), nanos - start);
        assertEquals(Phase.STOPPED, client.phase());
        int before = calls.size();
        advance(Duration.ofMinutes(1));
        assertEquals(before, calls.size());
        assertEquals(ControllerState.MemberState.ACTIVE, store.current().controller().members().get("pod-1").state());
    }

    @Test
    void eachAttemptIsBoundedByTheTimeLeft() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        CompletableFuture<Boolean> left = client.depart(Duration.ofMillis(2_500));
        assertEquals(Duration.ofSeconds(1), last().connectTimeout);
        assertEquals(Duration.ofMillis(2_500), last().responseTimeout);

        advance(Duration.ofMillis(2_500));
        assertFalse(left.join(), "a silent attempt ends at the budget, not at the call timeout");
        assertEquals(1, departures());
    }

    @Test
    void aBudgetShorterThanTheConnectTimeoutShortensIt() {
        publish(1);
        client = newClient("pod-2", "inc-2", Map.of());
        joinAndFirstPoll();
        client.depart(Duration.ofMillis(400));
        assertEquals(Duration.ofMillis(400), last().connectTimeout);
        assertEquals(Duration.ofMillis(400), last().responseTimeout);
    }

    @Test
    void aZeroOrNegativeBudgetCancelsThePollAndSendsNothing() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        Pending poll = last();
        CompletableFuture<Boolean> left = client.depart(Duration.ZERO);
        assertFalse(left.join());
        assertTrue(poll.cancelled);
        assertEquals(0, departures());
        assertEquals(Phase.STOPPED, client.phase());
        advance(Duration.ofMinutes(1));
        assertEquals(0, departures());
        assertEquals(ControllerState.MemberState.ACTIVE, store.current().controller().members().get("pod-1").state());
    }

    @Test
    void aDepartureDoesNotWaitForAScheduledPollRetry() {
        publish(1);
        desired.shuttingDown = true;
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        assertTrue(tasks.stream().anyMatch(t -> !t.cancelled()[0] && t.due() - nanos >= Duration.ofSeconds(3).toNanos() && t.due() - nanos <= Duration.ofSeconds(7).toNanos()),
                "the shutdown-marked answer left the next poll scheduled about five seconds away");
        long polls = calls.stream().filter(c -> c.path.equals(ControllerProtocol.POLL_PATH)).count();

        CompletableFuture<Boolean> left = client.depart(BUDGET);
        assertEquals(ControllerProtocol.DEPART_PATH, last().path, "sent at once, not after the retry");
        serve(last());
        assertTrue(left.join());
        advance(Duration.ofMinutes(1));
        assertEquals(polls, calls.stream().filter(c -> c.path.equals(ControllerProtocol.POLL_PATH)).count(), "the cancelled retry starts no poll");
    }

    @Test
    void aStalledCancellationConsumesTheBudgetAndLeavesTheDepartureUnconfirmed() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        slowCancels = true;
        serve(last());
        Pending poll = last();
        int before = calls.size();

        CompletableFuture<Boolean> left = client.depart(Duration.ofSeconds(5));
        assertTrue(poll.cancelled);
        advance(Duration.ofSeconds(4));
        assertFalse(left.isDone());
        assertEquals(before, calls.size());
        advance(Duration.ofSeconds(1));
        assertFalse(left.join());
        assertEquals(0, departures());
        assertEquals(Phase.STOPPED, client.phase());

        publish(8);
        poll.future.complete(new ControllerClient.Reply(200, desired.json()));
        advance(Duration.ofMinutes(1));
        assertEquals(before, calls.size(), "the late result starts nothing");
        assertEquals(1, client.snapshot().version());
    }

    @Test
    void aLateResponseAfterTheBudgetChangesNothing() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        slowCancels = true;
        serve(last());
        Pending poll = last();
        CompletableFuture<Boolean> left = client.depart(Duration.ofSeconds(3));
        poll.future.completeExceptionally(new java.io.IOException("settled"));
        Pending departure = last();
        assertEquals(ControllerProtocol.DEPART_PATH, departure.path);
        advance(Duration.ofSeconds(3));
        assertFalse(left.join());
        assertTrue(departure.cancelled);

        // the controller may record it although the proxy gave up waiting; the proxy neither learns it nor acts on it
        serve(departure);
        assertFalse(left.join());
        advance(Duration.ofMinutes(1));
        assertEquals(1, departures());
        assertEquals(Phase.STOPPED, client.phase());
    }

    @Test
    void aSuccessProcessedAfterTheDeadlineDoesNotConfirmWhenItsTimerHasNotRun() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        CompletableFuture<Boolean> left = client.depart(Duration.ofSeconds(3));
        Pending departure = last();
        assertEquals(ControllerProtocol.DEPART_PATH, departure.path);
        nanos += Duration.ofSeconds(4).toNanos();
        reply(departure, 200, "{}");
        assertFalse(left.join());
        assertEquals(Phase.STOPPED, client.phase());
    }

    @Test
    void aCancellationSettledAfterTheDeadlineStartsNoAttempt() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        slowCancels = true;
        serve(last());
        Pending poll = last();
        CompletableFuture<Boolean> left = client.depart(Duration.ofSeconds(3));
        nanos += Duration.ofSeconds(4).toNanos();
        int before = calls.size();
        poll.future.completeExceptionally(new java.io.IOException("settled"));
        assertFalse(left.join());
        assertEquals(before, calls.size());
        assertEquals(0, departures());
    }

    @Test
    void timeSpentCancellingCountsAgainstTheBudget() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        serve(last());
        cancelCost = Duration.ofSeconds(2);
        long start = nanos;
        CompletableFuture<Boolean> left = client.depart(Duration.ofSeconds(3));
        Pending departure = last();
        assertEquals(ControllerProtocol.DEPART_PATH, departure.path);
        assertTrue(departure.connectTimeout.compareTo(Duration.ofSeconds(1)) <= 0 && departure.responseTimeout.compareTo(Duration.ofSeconds(1)) <= 0);
        advance(Duration.ofSeconds(1));
        assertFalse(left.join());
        assertEquals(Duration.ofSeconds(3).toNanos(), nanos - start);
    }

    @Test
    void timeThatPassedBeforeTheClientWasCalledIsNotGivenBack() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        long end = nanos + Duration.ofSeconds(3).toNanos();
        java.util.function.Supplier<Duration> remaining = () -> Duration.ofNanos(Math.max(0, end - nanos));
        nanos += Duration.ofSeconds(2).toNanos();
        CompletableFuture<Boolean> left = client.depart(remaining);
        Pending departure = last();
        assertEquals(ControllerProtocol.DEPART_PATH, departure.path);
        assertTrue(departure.responseTimeout.compareTo(Duration.ofSeconds(1)) <= 0);
        advance(Duration.ofSeconds(1));
        assertFalse(left.join());
        assertEquals(Duration.ZERO, remaining.get());
    }

    @Test
    void aDeadlineThatPassedBeforeTheClientWasCalledSendsNothing() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        long end = nanos + Duration.ofSeconds(3).toNanos();
        nanos += Duration.ofSeconds(4).toNanos();
        assertFalse(client.depart(() -> Duration.ofNanos(Math.max(0, end - nanos))).join());
        assertEquals(0, departures());
    }

    @Test
    void aBudgetSpentWhileCancellingSendsNothing() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        serve(last());
        cancelCost = Duration.ofSeconds(5);
        CompletableFuture<Boolean> left = client.depart(Duration.ofSeconds(3));
        assertFalse(left.join());
        assertEquals(0, departures());
    }

    @Test
    void aPermanentRefusalEndsTheDepartureAtOnceWithoutRetrying() {
        for (Outcome outcome : List.of(Outcome.FENCED, Outcome.PRIOR_INCARNATION, Outcome.STALE, Outcome.NOT_ISSUED, Outcome.UNKNOWN_MEMBER)) {
            calls.clear();
            open.clear();
            tasks.clear();
            publish(1);
            client = newClient("pod-" + outcome, "inc-r", Map.of());
            joinAndFirstPoll();
            CompletableFuture<Boolean> left = client.depart(BUDGET);
            reply(last(), 409, ControllerProtocol.body(new Result(outcome, 1)));
            assertFalse(left.join(), outcome.toString());
            advance(Duration.ofMinutes(1));
            assertEquals(1, departures(), outcome.toString());
        }
    }

    @Test
    void aDepartureOfAnIncarnationThatWasReplacedIsRefusedAndLeavesTheReplacementActive() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        long replacement = membership.issueCounter("pod-1", "inc-2", 1).value();
        assertTrue(membership.register("pod-1", "inc-2", replacement).ok());

        CompletableFuture<Boolean> left = client.depart(BUDGET);
        serve(last());
        assertFalse(left.join());
        assertEquals(1, departures());
        assertEquals(ControllerState.MemberState.ACTIVE, store.current().controller().members().get("pod-1").state());
        assertEquals("inc-2", store.current().controller().members().get("pod-1").incarnationId());
        assertTrue(logged(Level.WARNING).stream().anyMatch(l -> l.contains("refused the departure") && l.contains("pod-1")), logged(Level.WARNING).toString());
    }

    @Test
    void aClosedRegistrationCountsAsRecordedBecauseTheDepartureIsIdempotent() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        CompletableFuture<Boolean> left = client.depart(BUDGET);
        reply(last(), 409, ControllerProtocol.body(new Result(Outcome.CLOSED, 0)));
        assertTrue(left.join());
    }

    @Test
    void closingEndsADepartureInProgressAndIgnoresItsLateResult() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        CompletableFuture<Boolean> left = client.depart(BUDGET);
        Pending departure = last();
        client.close();
        assertFalse(left.join());
        assertTrue(departure.cancelled);
        advance(Duration.ofMinutes(1));
        assertEquals(1, departures());
    }

    @Test
    void closingStopsPollingWithoutADeparture() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        int before = calls.size();
        client.close();
        serve(last());
        advance(Duration.ofMinutes(1));
        assertEquals(before, calls.size());
        assertEquals(Phase.STOPPED, client.phase());
        assertNotNull(client.snapshot());
        assertEquals(ControllerState.MemberState.ACTIVE, store.current().controller().members().get("pod-1").state());
    }

    @Test
    void theClientRefusesAPollTimeoutThatCouldCutAnIdleLongPoll() {
        assertThrows(IllegalArgumentException.class, () -> new ControllerClient.Timing(Duration.ofSeconds(1), Duration.ofSeconds(5), Duration.ofSeconds(10),
                Duration.ofSeconds(1), Duration.ofSeconds(10)));
    }

    @Test
    void aTimedOutPollIsCancelledAndTheNextOneWaitsUntilTheTransportSettledIt() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        slowCancels = true;
        serve(last());
        Pending slow = last();
        int before = calls.size();

        advance(Duration.ofSeconds(15));
        assertTrue(slow.cancelled);
        assertFalse(client.connected());
        advance(Duration.ofMinutes(5));
        assertEquals(before, calls.size());
        assertEquals(List.of(slow), open);

        publish(9);
        slow.future.complete(new ControllerClient.Reply(200, desired.json()));
        assertEquals(1, client.snapshot().version());
        assertEquals(before + 1, calls.size());
        assertEquals(List.of(last()), open);
        assertEquals(1, maxPolls);
        serve(last());
        assertEquals(9, client.snapshot().version());
    }

    @Test
    void closingCancelsThePollAndIgnoresItsLateCompletion() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        slowCancels = true;
        serve(last());
        Pending poll = last();
        int before = calls.size();

        client.close();
        assertTrue(poll.cancelled);
        publish(5);
        serve(poll);
        advance(Duration.ofMinutes(1));
        assertEquals(before, calls.size());
        assertEquals(1, client.snapshot().version());
        assertEquals(Phase.STOPPED, client.phase());
    }

    @Test
    void aDepartureCancelsThePollAndIsSentOnlyAfterItSettled() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        slowCancels = true;
        serve(last());
        Pending poll = last();
        int before = calls.size();

        CompletableFuture<Boolean> left = client.depart(BUDGET);
        assertTrue(poll.cancelled);
        assertEquals(before, calls.size());
        assertFalse(left.isDone());

        poll.future.completeExceptionally(new java.io.IOException("reset"));
        assertEquals(before + 1, calls.size());
        assertEquals(ControllerProtocol.DEPART_PATH, last().path);
        assertEquals(List.of(last()), open);
        serve(last());
        assertTrue(left.join());
        assertEquals(1, maxPolls);
    }

    @Test
    void aCapturedStateThatIsStillUnknownIsAppliedAndKeepsItsFreezeAndIsNotSleeping() {
        publish(1);
        desired.capture = null;
        desired.frozen = true;
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();

        ProxySnapshot s = client.snapshot();
        assertTrue(client.ready());
        assertFalse(s.captureKnown());
        assertNull(s.captureState());
        assertTrue(s.frozen());
        assertFalse(s.versionMismatch());

        desired.capture = "RECORDING";
        desired.frozen = false;
        publish(2);
        serve(last());
        assertEquals(org.keycloak.switchyard.common.CaptureState.RECORDING, client.snapshot().captureState());
        desired.capture = null;
        publish(3);
        reply(last(), 200, desired.json().replace("}", ",\"captureState\":null}"));
        assertFalse(client.snapshot().captureKnown());
        assertEquals(3, client.snapshot().version());
    }

    @Test
    void anUnrecognizedCaptureStateIsABadReplyNotAnUnknownOne() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        reply(last(), 200, desired.json().replace("SLEEPING", "NAPPING"));
        assertFalse(client.connected());
        assertEquals(1, client.snapshot().version());
    }

    @Test
    void invalidCounterSessionAndRegistrationAnswersAreFailuresThatRetryTheSameStep() {
        client = newClient("pod-1", "inc-1", Map.of());
        client.start();
        for (String bad : List.of("{\"outcome\":\"OK\",\"value\":0}", "{\"outcome\":\"OK\"}", "{\"value\":-4}", "{\"value\":\"7\"}",
                "{\"value\":1.5}", "{\"value\":99999999999999999999999}")) {
            reply(last(), 200, bad);
            assertEquals(Phase.COUNTER, client.phase(), bad);
            untilCallOpen();
            assertEquals(ControllerProtocol.COUNTER_PATH, last().path);
            assertEquals(1, open.size());
        }
        reply(last(), 200, "{\"value\":4}");
        assertEquals(Phase.REGISTER, client.phase());
        reply(last(), 200, "{\"value\":5}");
        assertEquals(Phase.REGISTER, client.phase());
        untilCallOpen();
        reply(last(), 200, "{\"value\":4}");
        assertEquals(Phase.SESSION, client.phase());
        reply(last(), 200, "{\"value\":0}");
        assertEquals(Phase.SESSION, client.phase());
        untilCallOpen();
        reply(last(), 200, "{\"value\":1}");
        assertEquals(Phase.POLL, client.phase());
        assertFalse(client.ready());
    }

    @Test
    void invalidStateVersionsAndDrainTimesAreRejectedAndHugeOnesDoNotOverflow() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        ProxySnapshot kept = client.snapshot();
        String ok = desired.json();
        for (String bad : List.of(ok.replace("\"version\":1", "\"version\":-1"), ok.replace("\"version\":1", "\"version\":1.5"),
                ok.replace("\"version\":1", "\"version\":\"1\""), ok.replace("\"version\":1", "\"version\":99999999999999999999999"),
                ok.replace("\"version\":1", "\"version\":null"), ok.replace("}", ",\"remainingDrainMs\":-5}"),
                ok.replace("}", ",\"remainingDrainMs\":2.5}"), ok.replace("}", ",\"remainingDrainMs\":\"9\"}"),
                ok.replace("}", ",\"remainingDrainMs\":-99999999999999999999999}"), ok.replace("\"closing\":false", "\"closing\":\"no\""))) {
            reply(lastOpen(ControllerProtocol.POLL_PATH), 200, bad);
            assertFalse(client.connected(), bad);
            assertSame(kept, client.snapshot());
            untilCallOpen();
        }
        nanos = Long.MAX_VALUE - 1_000;
        for (String huge : List.of("9223372036854775807", "99999999999999999999999")) {
            reply(lastOpen(ControllerProtocol.POLL_PATH), 200, ok.replace("}", ",\"remainingDrainMs\":" + huge + "}"));
            assertTrue(client.connected());
            Duration left = client.snapshot().remainingDrain(nanos);
            assertTrue(left.compareTo(Duration.ofDays(365 * 10)) > 0, "left " + left);
            assertFalse(client.snapshot().drainExpired(nanos));
        }
    }

    @Test
    void aTransportThatThrowsOrReturnsNothingIsAFailureAndTheStateMachineKeepsRetrying() {
        List<ControllerClient.Operation> script = new ArrayList<>();
        script.add(null);
        int[] sent = new int[1];
        ControllerClient.Scheduler scheduler = (delay, run) -> {
            tasks.add(new Task(nanos + delay.toNanos(), run, new boolean[1]));
            return () -> {
            };
        };
        client = new ControllerClient("pod-1", "inc-1", VERSION, (p, b, c, r) -> {
            sent[0]++;
            return switch (sent[0]) {
                case 1 -> null;
                case 2 -> new ControllerClient.Operation() {
                    @Override
                    public CompletionStage<ControllerClient.Reply> result() {
                        throw new IllegalStateException("no stage");
                    }

                    @Override
                    public void cancel() {
                    }
                };
                default -> new ControllerClient.Operation() {
                    @Override
                    public CompletionStage<ControllerClient.Reply> result() {
                        return new CompletableFuture<>();
                    }

                    @Override
                    public void cancel() {
                    }
                };
            };
        }, scheduler, () -> 0.5, ControllerClient.Timing.DEFAULT, new LocalAdmission(() -> nanos) {
            @Override
            public Reading sample(boolean nothingApplied) {
                throw new IllegalStateException("counts");
            }
        });
        client.start();
        advance(Duration.ofSeconds(1));
        advance(Duration.ofSeconds(2));
        assertEquals(3, sent[0]);
        assertEquals(Phase.COUNTER, client.phase());
    }

    @Test
    void aThrowingCountSourceIsAFailedPollNotAStrandedClient() {
        publish(1);
        boolean[] fail = {false};
        ControllerClient.Scheduler scheduler = (delay, run) -> {
            tasks.add(new Task(nanos + delay.toNanos(), run, new boolean[1]));
            return () -> {
            };
        };
        ControllerClient.Transport transport = (path, body, connect, response) -> {
            Pending p = new Pending(path, body, connect, response);
            calls.add(p);
            open.add(p);
            p.stage = p.future.whenComplete((r, e) -> open.remove(p));
            return p;
        };
        client = new ControllerClient("pod-1", "inc-1", VERSION, transport, scheduler, () -> 0.5, ControllerClient.Timing.DEFAULT, new LocalAdmission(() -> nanos) {
            @Override
            public Reading sample(boolean nothingApplied) {
                if (fail[0]) {
                    throw new IllegalStateException("counts");
                }
                return super.sample(nothingApplied);
            }
        });
        joinAndFirstPoll();
        fail[0] = true;
        int before = calls.size();
        serve(last());
        assertEquals(before, calls.size());
        fail[0] = false;
        advance(Duration.ofSeconds(1));
        assertEquals(before + 1, calls.size());
    }

    @Test
    void aTransportThatAnswersAtOnceDoesNotRecurseWithoutLimit() {
        int[] sent = new int[1];
        int limit = 20_000;
        ControllerClient.Scheduler scheduler = (delay, run) -> () -> {
        };
        client = new ControllerClient("pod-1", "inc-1", VERSION, (path, body, connect, response) -> {
            sent[0]++;
            CompletableFuture<ControllerClient.Reply> future = new CompletableFuture<>();
            if (sent[0] <= limit) {
                try {
                    JsonNode b = MAPPER.readTree(body);
                    Result r = switch (path) {
                        case ControllerProtocol.COUNTER_PATH -> new Result(Outcome.OK, 1);
                        case ControllerProtocol.REGISTER_PATH -> new Result(Outcome.OK, 1);
                        default -> new Result(Outcome.OK, 1);
                    };
                    future.complete(path.equals(ControllerProtocol.POLL_PATH) ? new ControllerClient.Reply(200, desired.json())
                            : new ControllerClient.Reply(ControllerProtocol.status(r), ControllerProtocol.body(r)));
                    assertNotNull(b);
                } catch (Exception e) {
                    future.completeExceptionally(e);
                }
            }
            return new ControllerClient.Operation() {
                @Override
                public CompletionStage<ControllerClient.Reply> result() {
                    return future;
                }

                @Override
                public void cancel() {
                }
            };
        }, scheduler, () -> 0.5, ControllerClient.Timing.DEFAULT, new LocalAdmission(() -> nanos));
        client.start();
        assertEquals(limit + 1, sent[0]);
        assertTrue(client.ready());
    }

    @Test
    void aVersionBelowWhatTheProxyAppliedMakesItReportNothingAndApplyTheControllersCurrentState() {
        publish(5);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        assertEquals(5, client.snapshot().version());
        var c = store.current().controller();
        store.compareAndSetController(c, new ControllerState(2, null, null, c.counterHighWater(), c.sessionHighWater(), c.members()));
        desired.version = 2;
        desired.mode = "GREEN";

        serve(last());
        assertEquals(5, client.snapshot().version());
        assertEquals(ControllerProtocol.POLL_PATH, last().path);
        assertTrue(last().body.path("appliedVersion").isNull());
        assertFalse(membership.acknowledged(2));
        serve(last());
        assertEquals(2, client.snapshot().version());
        assertEquals(Mode.GREEN, client.snapshot().mode());
        assertEquals(2, last().body.path("appliedVersion").asLong());
        serve(last());
        assertTrue(membership.acknowledged(2));
        assertEquals(1, maxPolls);
    }

    @Test
    void aProxyThatAppliedNothingDoesNotClearAVersionZeroBarrierAndOnlyApplyingDoes() {
        desired.version = 0;
        client = newClient("pod-1", "inc-1", Map.of());
        client.start();
        serve(last());
        serve(last());
        serve(last());
        assertEquals(ControllerProtocol.POLL_PATH, last().path);
        assertTrue(last().body.path("appliedVersion").isNull());
        assertFalse(membership.acknowledged(0));

        serve(last());
        assertFalse(membership.acknowledged(0));
        assertNull(membership.latestSample("pod-1").appliedVersion());
        assertTrue(client.ready());
        assertEquals(0L, last().body.path("appliedVersion").asLong());
        serve(last());
        assertTrue(membership.acknowledged(0));
        assertEquals(0L, membership.latestSample("pod-1").appliedVersion());
    }

    @Test
    void aReconnectingProxyReportsNothingUntilItAppliesTheStateOfItsNewSession() {
        publish(3);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        assertEquals(3, client.snapshot().version());
        serve(last());
        assertTrue(membership.acknowledged(3));
        var kept = client.snapshot();

        var gone = new Result(ProxyMembership.Outcome.NO_SESSION, 0);
        reply(last(), ControllerProtocol.status(gone), ControllerProtocol.body(gone));
        assertEquals(ControllerProtocol.SESSION_PATH, last().path);
        serve(last());
        assertEquals(ControllerProtocol.POLL_PATH, last().path);
        assertEquals(3L, last().body.path("appliedVersion").asLong());
        assertSame(kept, client.snapshot());
    }

    @Test
    void aProxyThatAppliedVersionThreeAcknowledgesNothingOnARestartedControllerAtVersionZeroUntilItAppliedThatState() {
        publish(3);
        desired.rules = RULES_ONE;
        desired.hash = hash(RULES_ONE);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        serve(last());
        assertTrue(membership.acknowledged(3));
        var old = client.snapshot();
        assertEquals(3, old.version());
        assertEquals(Mode.BLUE, old.mode());

        membership = new ProxyMembership(store);
        publish(0);
        desired.mode = "GREEN";
        desired.rules = RULES_FOUR;
        desired.hash = hash(RULES_FOUR);
        assertFalse(membership.acknowledged(0));

        serve(last());
        assertEquals(ControllerProtocol.SESSION_PATH, last().path);
        serve(last());
        assertEquals(ControllerProtocol.POLL_PATH, last().path);
        assertEquals(3L, last().body.path("appliedVersion").asLong());
        assertSame(old, client.snapshot());

        serve(last());
        untilCallOpen();
        assertEquals(ControllerProtocol.POLL_PATH, last().path);
        assertTrue(last().body.path("appliedVersion").isNull());
        assertSame(old, client.snapshot());
        assertFalse(membership.acknowledged(0));

        serve(last());
        assertEquals(0, client.snapshot().version());
        assertEquals(Mode.GREEN, client.snapshot().mode());
        assertEquals(hash(RULES_FOUR), ((WriteRules) client.snapshot().installedRules()).sha256());
        assertNull(membership.latestSample("pod-1").appliedVersion());
        assertFalse(membership.acknowledged(0));
        assertEquals(ControllerProtocol.POLL_PATH, last().path);
        assertEquals(0L, last().body.path("appliedVersion").asLong());

        serve(last());
        assertTrue(membership.acknowledged(0));
        assertEquals(0L, membership.latestSample("pod-1").appliedVersion());
    }

    @Test
    void invalidRulesNeverReplaceOrAcknowledgeTheLastAppliedSnapshot() {
        publish(1);
        desired.rules = RULES_ONE;
        desired.hash = hash(RULES_ONE);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        ProxySnapshot old = client.snapshot();
        assertEquals(hash(RULES_ONE), ((WriteRules) old.installedRules()).sha256());

        publish(2);
        desired.mode = "GREEN";
        desired.rules = RULES_FOUR;
        desired.hash = hash(RULES_ONE);
        serve(last());
        assertSame(old, client.snapshot());
        assertFalse(membership.acknowledged(2));

        desired.hash = hash(RULES_FOUR);
        untilCallOpen();
        assertEquals(1L, last().body.path("appliedVersion").asLong());
        serve(last());
        ProxySnapshot current = client.snapshot();
        assertEquals(2, current.version());
        assertEquals(Mode.GREEN, current.mode());
        assertEquals(hash(RULES_FOUR), ((WriteRules) current.installedRules()).sha256());
        assertFalse(membership.acknowledged(2));
        serve(last());
        assertTrue(membership.acknowledged(2));
    }

    @Test
    void aReloadResetsWarningsEvenWhenItsRulesAreUnchanged() {
        publish(1);
        desired.rules = RULES_ONE;
        desired.hash = hash(RULES_ONE);
        desired.rulesRevision = 1;
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        assertEquals(0, warningResets);

        publish(2);
        desired.mode = "GREEN";
        serve(last());
        assertEquals(0, warningResets, "a mode update is not a rules reload");

        publish(3);
        desired.rulesRevision = 3;
        serve(last());
        assertEquals(1, warningResets);
        assertEquals(3L, last().body.path("appliedVersion").asLong());
    }

    @Test
    void registrationSessionAndFirstConfigurationLogAtInfoOnceAndPollsLogNothing() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        for (int i = 0; i < 5; i++) {
            serve(last());
        }

        List<String> info = logged(Level.INFO);
        assertEquals(4, info.size(), info.toString());
        assertTrue(info.get(0).startsWith("Proxy pod-1 registered: incarnation inc-1, registration counter 1"), info.get(0));
        assertTrue(info.get(1).contains("Registered proxy pod-1 (incarnation inc-1, version 1.2.3)") && info.get(1).contains("registration counter 1"), info.get(1));
        assertTrue(info.get(2).contains("Opened polling session 1 of proxy pod-1 (incarnation inc-1, version 1.2.3)"), info.get(2));
        assertTrue(info.get(3).contains("first configuration") && info.get(3).contains("desired state version 1") && info.get(3).contains("controller version 1.2.3")
                && info.get(3).contains("mode BLUE") && info.get(3).contains("capture state SLEEPING"), info.get(3));
        assertEquals(List.of(), logged(Level.WARNING));
    }

    @Test
    void lostContactWarnsOnceWithItsContextAndRecoveryLogsAtInfoOnce() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        int infoBefore = logged(Level.INFO).size();

        reply(last(), 503, "secret-body");
        for (int i = 0; i < 3; i++) {
            untilCallOpen();
            reply(last(), 503, "secret-body");
        }

        List<String> warnings = logged(Level.WARNING);
        assertEquals(1, warnings.size(), warnings.toString());
        String line = warnings.get(0);
        assertTrue(line.contains("proxy pod-1 (incarnation inc-1, version 1.2.3)") && line.contains("phase POLL") && line.contains("HTTP status 503")
                && line.contains("Serving mode BLUE") && line.contains("desired state version 1") && line.contains("controller version 1.2.3"), line);
        assertFalse(line.contains("secret-body"), line);
        assertEquals(List.of(), logged(Level.SEVERE));

        untilCallOpen();
        serve(last());
        List<String> info = logged(Level.INFO);
        assertEquals(infoBefore + 1, info.size(), info.toString());
        assertTrue(info.get(infoBefore).startsWith("Regained contact with the controller for proxy pod-1"), info.get(infoBefore));
        serve(last());
        assertEquals(infoBefore + 1, logged(Level.INFO).size());

        reply(last(), 500, "");
        assertEquals(2, logged(Level.WARNING).size());
    }

    @Test
    void aControllerThatIsDownAtStartWarnsOnceBeforeTheFirstConfiguration() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        client.start();
        reply(last(), 503, "");
        untilCallOpen();
        reply(last(), 503, "");

        List<String> warnings = logged(Level.WARNING);
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("phase COUNTER") && warnings.get(0).contains("No configuration is applied yet"), warnings.get(0));
    }

    @Test
    void aPermanentRefusalLogsAnErrorWithTheReasonAndTheAction() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        var m = store.current().controller().members().get("pod-1");
        membership.fence("pod-1", "inc-1", m.registrationCounter(), "ops", true);
        serve(last());

        List<String> errors = logged(Level.SEVERE);
        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("proxy pod-1 (incarnation inc-1, version 1.2.3)") && errors.get(0).contains("while POLL") && errors.get(0).contains("fenced")
                && errors.get(0).contains("keeps serving its last applied configuration") && errors.get(0).contains("restart the proxy") && errors.get(0).contains("report it as fenced"), errors.get(0));
        advance(Duration.ofMinutes(5));
        assertEquals(1, logged(Level.SEVERE).size());
    }

    @Test
    void aPermanentRefusalBeforeTheFirstConfigurationSaysTheProxyStaysNotReady() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        client.start();
        for (String path : List.of(ControllerProtocol.COUNTER_PATH, ControllerProtocol.REGISTER_PATH, ControllerProtocol.SESSION_PATH)) {
            assertEquals(path, last().path);
            serve(last());
        }
        assertEquals(ControllerProtocol.POLL_PATH, last().path);
        var m = store.current().controller().members().get("pod-1");
        membership.fence("pod-1", "inc-1", m.registrationCounter(), "ops", true);
        serve(last());

        List<String> errors = logged(Level.SEVERE);
        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("has no applied configuration, so it stays not ready") && errors.get(0).contains("let it join and become ready")
                && errors.get(0).contains("restart the proxy"), errors.get(0));
        assertFalse(errors.get(0).contains("keeps serving"), errors.get(0));
    }

    @Test
    void invalidReceivedRulesLogAnErrorOncePerVersionWithoutTheirText() {
        publish(1);
        desired.rules = RULES_ONE;
        desired.hash = hash(RULES_ONE);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();

        publish(2);
        desired.rules = RULES_FOUR;
        desired.hash = hash(RULES_ONE);
        serve(last());
        untilCallOpen();
        serve(last());

        List<String> errors = logged(Level.SEVERE);
        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("version 2") && errors.get(0).contains("keeps its installed rules") && errors.get(0).contains("correct the rules file of the controller"),
                errors.get(0));
        assertFalse(errors.get(0).contains("four"), errors.get(0));
        assertEquals(1, logged(Level.WARNING).size());
    }

    @Test
    void aRepeatedDepartureOfAClosedProxyLogsItsDepartureOnce() {
        publish(1);
        client = newClient("pod-1", "inc-1", Map.of());
        joinAndFirstPoll();
        long counter = store.current().controller().members().get("pod-1").registrationCounter();

        assertEquals(Outcome.OK, membership.depart("pod-1", "inc-1", counter).outcome());
        assertEquals(Outcome.OK, membership.depart("pod-1", "inc-1", counter).outcome());

        List<String> departures = logged(Level.INFO).stream().filter(l -> l.contains("departed")).toList();
        assertEquals(1, departures.size(), departures.toString());
        assertTrue(departures.get(0).contains("Proxy pod-1 departed: incarnation inc-1, registration counter " + counter), departures.get(0));
    }
}
