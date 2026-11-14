// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClientSessionSnapshot;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.PasswordCredential;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.UserUpsert;
import org.testcontainers.Testcontainers;

/**
 * The apply endpoint on the new version (T-6), fed with batches built by the test; capture is covered by {@code CaptureIT}.
 */
class ApplyIT {

    private static final String PUBLIC_URL = "http://switchyard.test:8080";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final List<String> INGESTED = Collections.synchronizedList(new ArrayList<>());

    private static HttpServer ingestion;
    private static SwitchyardEnvironment environment;
    private static KeycloakNode target;

    @BeforeAll
    static void start() throws IOException {
        ingestion = HttpServer.create(new InetSocketAddress(0), 0);
        ingestion.createContext("/", exchange -> {
            INGESTED.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        ingestion.start();
        int port = ingestion.getAddress().getPort();
        Testcontainers.exposeHostPorts(port);
        environment = SwitchyardEnvironment.start(PUBLIC_URL, "http://host.testcontainers.internal:" + port + "/ingest");
        environment.cloneOldDatabase();
        target = environment.startNew();
    }

    @AfterAll
    static void stop() {
        if (environment != null) {
            environment.close();
        }
        if (ingestion != null) {
            ingestion.stop(0);
        }
    }

    @AfterEach
    void resetClock() {
        target.setTimeOffset(0);
    }

    @Test
    void sessionKeepsItsStartTimeAndItsRefreshTokenWorks() {
        Secrets secrets = environment.secrets();
        JsonNode tokens = new Browser(PUBLIC_URL, environment.oldNode().baseUrl())
                .login(SwitchyardEnvironment.USERNAME, secrets.userPassword(), secrets.clientSecret());
        String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
        String userId = userId(environment.oldNode(), SwitchyardEnvironment.USERNAME);
        JsonNode source = session(environment.oldNode(), userId, sid);
        int started = (int) (source.get("start").asLong() / 1000);
        int lastAccess = (int) (source.get("lastAccess").asLong() / 1000);
        Map<String, String> clientNotes = Map.of("startedAt", Integer.toString(started), "userSessionStartedAt", Integer.toString(started));
        SessionSync sync = new SessionSync(sid, userId, SwitchyardEnvironment.USERNAME, source.get("ipAddress").asText(), "openid-connect", false,
                started, lastAccess, Map.of(), List.of(new ClientSessionSnapshot(SwitchyardEnvironment.CLIENT_ID, SwitchyardEnvironment.REDIRECT_URI,
                        "AUTHENTICATE", started, lastAccess, clientNotes)));
        // The target's clock runs a minute ahead, so a start time set by the target would differ from the original (D-11).
        target.setTimeOffset(60);
        int ingestedBefore = INGESTED.size();

        assertEquals(204, apply(target, secrets.switchyardSecret(), batch(sync)).statusCode());
        assertEquals(204, apply(target, secrets.switchyardSecret(), batch(sync)).statusCode(), "applying twice");

        JsonNode copied = session(target, userId, sid);
        assertEquals(source.get("start").asLong(), copied.get("start").asLong(), "user session start time");
        assertEquals(source.get("clients"), copied.get("clients"), "client sessions");
        assertEquals(ingestedBefore, INGESTED.size(), "an applied batch produces no batch");
        assertTrue(events(target, userId).isEmpty(), "no events on the target");

        JsonNode refreshed = new Browser(PUBLIC_URL, target.baseUrl()).refresh(tokens.get("refresh_token").asText(), secrets.clientSecret());
        assertEquals(sid, Browser.claims(refreshed.get("refresh_token").asText()).get("sid").asText());
    }

    @Test
    void userUpsertCreatesAUserThatCanLogIn() {
        Secrets secrets = environment.secrets();
        String password = "pw-" + UUID.randomUUID();
        // OLD hashes the password with its default algorithm; the admin API never returns the hash, so the test reads it from the database.
        String userId = environment.oldNode().admin().create("/" + SwitchyardEnvironment.REALM + "/users", Map.of("username", "bob", "enabled", true,
                "credentials", List.of(Map.of("type", "password", "value", password, "temporary", false))));
        UserUpsert upsert = new UserUpsert(userId, "bob", "bob@example.org", true, "Bob", "Builder", true, 1_700_000_000_000L,
                storedPassword(userId), List.of("switchyard-user"));
        assertTrue(upsert.password().credentialData().contains("argon2"), "OLD's default hash: " + upsert.password().credentialData());

        assertEquals(204, apply(target, secrets.switchyardSecret(), batch(upsert)).statusCode());
        assertEquals(204, apply(target, secrets.switchyardSecret(), batch(upsert)).statusCode(), "applying twice");

        JsonNode user = target.admin().get("/" + SwitchyardEnvironment.REALM + "/users/" + userId);
        assertEquals("bob@example.org", user.get("email").asText());
        assertEquals(1_700_000_000_000L, user.get("createdTimestamp").asLong());
        assertEquals(List.of("switchyard-user"), roleNames(userId));
        assertEquals(1, target.admin().get("/" + SwitchyardEnvironment.REALM + "/users/" + userId + "/credentials").size(), "one password");
        assertTrue(events(target, userId).isEmpty(), "no events on the target");

        new Browser(PUBLIC_URL, target.baseUrl()).login("bob", password, secrets.clientSecret());

        UserUpsert withoutRoles = new UserUpsert(userId, null, null, null, null, null, null, null, null, List.of());
        assertEquals(204, apply(target, secrets.switchyardSecret(), batch(withoutRoles)).statusCode());
        assertEquals(List.of(), roleNames(userId), "role mappings are exactly the listed ones");
    }

    @Test
    void logoutRemovesTheSessionAndAcceptsAnAbsentOne() {
        String secret = environment.secrets().switchyardSecret();
        String userId = userId(target, SwitchyardEnvironment.USERNAME);
        String sid = UUID.randomUUID().toString();
        int now = (int) (System.currentTimeMillis() / 1000);
        SessionSync sync = new SessionSync(sid, userId, SwitchyardEnvironment.USERNAME, "127.0.0.1", "openid-connect", false, now, now, Map.of(),
                List.of());
        assertEquals(204, apply(target, secret, batch(sync)).statusCode());
        assertTrue(hasSession(userId, sid));

        assertEquals(204, apply(target, secret, batch(new SessionLogout(sid, userId))).statusCode());
        assertFalse(hasSession(userId, sid));
        assertEquals(204, apply(target, secret, batch(new SessionLogout(sid, userId))).statusCode(), "absent session");
    }

    @Test
    void rejectionRollsBackTheWholeBatch() {
        String secret = environment.secrets().switchyardSecret();
        String userId = UUID.randomUUID().toString();
        int now = (int) (System.currentTimeMillis() / 1000);
        UserUpsert upsert = new UserUpsert(userId, "carol", null, null, null, null, true, null, null, List.of());
        SessionSync sync = new SessionSync(UUID.randomUUID().toString(), userId, "carol", "127.0.0.1", "openid-connect", false, now, now, Map.of(),
                List.of(new ClientSessionSnapshot("no-such-client", null, null, now, now, Map.of())));

        HttpResponse<String> response = apply(target, secret, batch(upsert, sync));

        assertEquals(422, response.statusCode());
        JsonNode body = read(response.body());
        assertEquals("not_applicable", body.get("error").asText());
        assertEquals(1, body.get("item").asInt());
        assertTrue(body.get("reason").asText().contains("no-such-client"), body.toString());
        assertTrue(target.admin().get("/" + SwitchyardEnvironment.REALM + "/users?exact=true&username=carol").isEmpty(), "nothing left behind");

        UserUpsert missingRole = new UserUpsert(userId, "carol", null, null, null, null, true, null, null, List.of("no-such-role"));
        assertEquals(422, apply(target, secret, batch(missingRole)).statusCode());
        assertTrue(target.admin().get("/" + SwitchyardEnvironment.REALM + "/users?exact=true&username=carol").isEmpty(), "nothing left behind");
    }

    @Test
    void wrongOrMissingSecretIsRejected() {
        UserUpsert upsert = new UserUpsert(UUID.randomUUID().toString(), "mallory", null, null, null, null, true, null, null, null);
        assertEquals(401, apply(target, "wrong", batch(upsert)).statusCode());
        assertEquals(401, apply(target, null, batch(upsert)).statusCode());
        assertTrue(target.admin().get("/" + SwitchyardEnvironment.REALM + "/users?exact=true&username=mallory").isEmpty());
    }

    @Test
    void unknownItemTypeIsNotApplicable() {
        String body = """
                {"schemaVersion":1,"batchId":"%s","sourceCluster":"OLD","realm":"%s","createdAt":0,"userIds":[],
                 "items":[{"type":"FUTURE_THING","userId":"x"}]}""".formatted(UUID.randomUUID(), SwitchyardEnvironment.REALM);
        HttpResponse<String> response = post(target, environment.secrets().switchyardSecret(), body);
        assertEquals(422, response.statusCode());
        assertEquals("not_applicable", read(response.body()).get("error").asText());
    }

    private static SwitchyardBatch batch(SwitchyardPayload... items) {
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.OLD, SwitchyardEnvironment.REALM,
                System.currentTimeMillis(), List.of(items).stream().map(SwitchyardPayload::userId).distinct().toList(), List.of(items));
    }

    private static HttpResponse<String> apply(KeycloakNode node, String secret, SwitchyardBatch batch) {
        try {
            return post(node, secret, MAPPER.writeValueAsString(batch));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static HttpResponse<String> post(KeycloakNode node, String secret, String body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(node.baseUrl() + "/realms/" + SwitchyardEnvironment.REALM + "/switchyard/apply"))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (secret != null) {
            request.header("Authorization", "Bearer " + secret);
        }
        try {
            return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static String userId(KeycloakNode node, String username) {
        return node.admin().get("/" + SwitchyardEnvironment.REALM + "/users?exact=true&username=" + username).get(0).get("id").asText();
    }

    private static JsonNode session(KeycloakNode node, String userId, String sid) {
        for (JsonNode session : node.admin().get("/" + SwitchyardEnvironment.REALM + "/users/" + userId + "/sessions")) {
            if (session.get("id").asText().equals(sid)) {
                return session;
            }
        }
        throw new AssertionError("No session " + sid + " on " + node.name());
    }

    private static boolean hasSession(String userId, String sid) {
        for (JsonNode session : target.admin().get("/" + SwitchyardEnvironment.REALM + "/users/" + userId + "/sessions")) {
            if (session.get("id").asText().equals(sid)) {
                return true;
            }
        }
        return false;
    }

    private static JsonNode events(KeycloakNode node, String userId) {
        return node.admin().get("/" + SwitchyardEnvironment.REALM + "/events?user=" + userId);
    }

    private static List<String> roleNames(String userId) {
        List<String> names = new ArrayList<>();
        target.admin().get("/" + SwitchyardEnvironment.REALM + "/users/" + userId + "/role-mappings/realm").forEach(role -> names.add(role.get("name").asText()));
        return names;
    }

    private static JsonNode read(String body) {
        try {
            return MAPPER.readTree(body);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The password credential of a user on {@code OLD}, as its database stores it. */
    private static PasswordCredential storedPassword(String userId) {
        List<String> rows = environment.queryOldDatabase(
                "select row_to_json(c) from credential c where c.user_id = '" + userId + "' and c.type = 'password'");
        assertEquals(1, rows.size(), "password credentials of " + userId + " on OLD");
        JsonNode row = read(rows.get(0));
        return new PasswordCredential(row.get("id").asText(), row.get("type").asText(), row.get("created_date").asLong(),
                row.get("secret_data").asText(), row.get("credential_data").asText(), row.get("priority").asInt());
    }
}
