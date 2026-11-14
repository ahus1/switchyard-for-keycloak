// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.UserUpsert;

/**
 * Capture and dispatch of the SPI against a stub ingestion endpoint (T-7).
 * Dispatch is synchronous, so a batch has arrived when the request that produced it returns.
 */
class CaptureIT {

    private static final String PUBLIC_URL = "http://switchyard.test:8080";
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private static IngestionStub ingestion;
    private static SwitchyardEnvironment environment;

    @BeforeAll
    static void start() {
        ingestion = IngestionStub.start();
        environment = SwitchyardEnvironment.start(PUBLIC_URL, ingestion.url());
        environment.cloneOldDatabase();
        environment.startNew();
    }

    @AfterAll
    static void stop() {
        if (environment != null) {
            environment.close();
        }
        if (ingestion != null) {
            ingestion.close();
        }
    }

    @BeforeEach
    void reset() {
        ingestion.mode(IngestionStub.Mode.ACCEPT);
        ingestion.clear();
    }

    @Test
    void loginRefreshAndLogoutAreCaptured() {
        Secrets secrets = environment.secrets();
        Browser browser = new Browser(PUBLIC_URL, environment.oldNode().baseUrl());

        JsonNode tokens = browser.login(SwitchyardEnvironment.USERNAME, secrets.userPassword(), secrets.clientSecret());
        String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
        List<SwitchyardBatch> login = batches();
        assertEquals(2, login.size(), "LOGIN and CODE_TO_TOKEN");
        for (SwitchyardBatch batch : login) {
            assertEquals(ClusterName.OLD, batch.sourceCluster());
            assertEquals(SwitchyardEnvironment.REALM, batch.realm());
            assertEquals(List.of("USER_UPSERT", "SESSION_SYNC"), types(batch));
            UserUpsert user = (UserUpsert) batch.items().get(0);
            assertEquals(SwitchyardEnvironment.USERNAME, user.username());
            assertEquals("alice@example.com", user.email());
            assertEquals(List.of("default-roles-switchyard", "switchyard-user"), user.realmRoles());
            assertNotNull(user.password(), "password credential");
            assertEquals(List.of(user.userId()), batch.userIds());
            SessionSync session = (SessionSync) batch.items().get(1);
            assertEquals(sid, session.sessionId());
            assertEquals(user.userId(), session.userId());
            assertEquals(List.of(SwitchyardEnvironment.CLIENT_ID), session.clientSessions().stream().map(c -> c.clientId()).toList());
        }

        ingestion.clear();
        JsonNode refreshed = browser.refresh(tokens.get("refresh_token").asText(), secrets.clientSecret());
        assertEquals(List.of(List.of("SESSION_SYNC")), batches().stream().map(CaptureIT::types).toList(), "refresh");

        ingestion.clear();
        browser.logout(refreshed.get("refresh_token").asText(), secrets.clientSecret());
        List<SwitchyardBatch> logout = batches();
        assertEquals(List.of(List.of("SESSION_LOGOUT")), logout.stream().map(CaptureIT::types).toList(), "logout");
        assertEquals(sid, ((SessionLogout) logout.get(0).items().get(0)).sessionId());
    }

    @Test
    void capturedPasswordLogsTheUserInOnTheOtherCluster() {
        Secrets secrets = environment.secrets();
        String username = "user-" + UUID.randomUUID();
        String password = "pw-" + UUID.randomUUID();
        environment.oldNode().admin().create("/" + SwitchyardEnvironment.REALM + "/users", Map.of("username", username, "enabled", true,
                "email", username + "@example.org", "firstName", "Dave", "lastName", "Example", "credentials", List.of(Map.of("type", "password", "value", password, "temporary", false))));
        new Browser(PUBLIC_URL, environment.oldNode().baseUrl()).login(username, password, secrets.clientSecret());
        IngestionStub.Received captured = ingestion.received().get(0);
        assertTrue(((UserUpsert) captured.batch().items().get(0)).password().credentialData().contains("argon2"), "OLD's default hash");

        assertEquals(204, applyOnNew(captured.body()));
        ingestion.clear();
        new Browser(PUBLIC_URL, environment.newNode().baseUrl()).login(username, password, secrets.clientSecret());

        assertTrue(batches().stream().allMatch(b -> b.sourceCluster() == ClusterName.NEW), "the login on NEW is captured on NEW");
        assertEquals(2, batches().size(), "a user that an apply created is captured like any other");
    }

    @Test
    void unreachableOrRejectingProxyNeitherDelaysNorFailsTheLogin() {
        Secrets secrets = environment.secrets();
        ingestion.mode(IngestionStub.Mode.STALL);
        long started = System.nanoTime();
        new Browser(PUBLIC_URL, environment.oldNode().baseUrl()).login(SwitchyardEnvironment.USERNAME, secrets.userPassword(), secrets.clientSecret());
        Duration elapsed = Duration.ofNanos(System.nanoTime() - started);
        assertTrue(elapsed.compareTo(Duration.ofSeconds(3)) < 0, "two dispatches of at most 300 ms each, took " + elapsed);

        ingestion.mode(IngestionStub.Mode.REJECT);
        new Browser(PUBLIC_URL, environment.oldNode().baseUrl()).login(SwitchyardEnvironment.USERNAME, secrets.userPassword(), secrets.clientSecret());

        String logs = environment.oldNode().logs();
        assertTrue(logs.contains("Dispatch failed for batch"), "one WARN per failed dispatch");
        UserUpsert user = (UserUpsert) ingestion.received().get(0).batch().items().get(0);
        for (String secret : List.of(secrets.switchyardSecret(), secrets.userPassword(), user.password().secretData(),
                user.password().credentialData())) {
            assertFalse(logs.contains(secret), "a secret in the log of OLD");
        }
    }

    @Test
    void concurrentRefreshesArriveInSnapshotOrder() throws Exception {
        Secrets secrets = environment.secrets();
        Browser browser = new Browser(PUBLIC_URL, environment.oldNode().baseUrl());
        String refreshToken = browser.login(SwitchyardEnvironment.USERNAME, secrets.userPassword(), secrets.clientSecret())
                .get("refresh_token").asText();
        ingestion.clear();

        int refreshes = 8;
        try (ExecutorService executor = Executors.newFixedThreadPool(refreshes)) {
            List<Future<JsonNode>> results = new ArrayList<>();
            for (int i = 0; i < refreshes; i++) {
                results.add(executor.submit(() -> new Browser(PUBLIC_URL, environment.oldNode().baseUrl()).refresh(refreshToken, secrets.clientSecret())));
            }
            for (Future<JsonNode> result : results) {
                result.get();
            }
        }

        List<SessionSync> syncs = batches().stream().map(b -> (SessionSync) b.items().get(0)).toList();
        assertEquals(refreshes, syncs.size());
        for (int i = 1; i < syncs.size(); i++) {
            assertTrue(syncs.get(i - 1).lastSessionRefresh() <= syncs.get(i).lastSessionRefresh(), "snapshot order at " + i);
        }
    }

    private static List<SwitchyardBatch> batches() {
        return ingestion.received().stream().map(IngestionStub.Received::batch).toList();
    }

    private static List<String> types(SwitchyardBatch batch) {
        return batch.items().stream().map(CaptureIT::type).toList();
    }

    private static String type(SwitchyardPayload payload) {
        return switch (payload) {
            case UserUpsert u -> "USER_UPSERT";
            case SessionSync s -> "SESSION_SYNC";
            case SessionLogout l -> "SESSION_LOGOUT";
        };
    }

    private static int applyOnNew(String body) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(environment.newNode().baseUrl() + "/realms/" + SwitchyardEnvironment.REALM + "/switchyard/apply"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + environment.secrets().switchyardSecret())
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        try {
            return HTTP.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
