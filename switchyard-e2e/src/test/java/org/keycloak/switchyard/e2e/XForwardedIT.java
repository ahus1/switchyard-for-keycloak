// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/**
 * A node started with {@code --proxy-headers=xforwarded} behind a proxy with {@code switchyard.proxy-headers=xforwarded} sees the client that a trusted
 * proxy names in {@code X-Forwarded-*} headers, as it would without the proxy: the address in its events, and the host, protocol and prefix in the
 * URLs it builds (R-TST-4, D-211).
 * <p>
 * Only the Maven profile {@code extended} runs it (D-50).
 */
class XForwardedIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CLIENT = "203.0.113.7";
    private static final String PUBLIC_REALM = "https://idp.example.org:8443/auth/realms/master";
    private static final Map<String, String> TRUSTED_PROXY_HEADERS = Map.of(
            "X-Forwarded-For", CLIENT,
            "X-Forwarded-Proto", "https",
            "X-Forwarded-Host", "idp.example.org:8443",
            "X-Forwarded-Prefix", "/auth");

    private static SwitchyardEnvironment environment;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(() -> environment == null ? "no environment" : environment.diagnostics());

    @BeforeAll
    static void start() {
        environment = SwitchyardEnvironment.startXForwarded();
        environment.blueNode().admin().put("/master/events/config", Map.of("eventsEnabled", true));
    }

    @AfterAll
    static void stop() {
        if (environment != null) {
            environment.close();
        }
    }

    @Test
    void theNodeSeesTheClientThatTheTrustedProxyNames() throws Exception {
        HttpResponse<String> token = send(HttpRequest.newBuilder(publicUri("/realms/master/protocol/openid-connect/token"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("grant_type=password&client_id=admin-cli&username=admin&password="
                        + URLEncoder.encode(environment.secrets().adminPassword(), StandardCharsets.UTF_8))));
        assertEquals(200, token.statusCode(), token.body());
        String accessToken = MAPPER.readTree(token.body()).get("access_token").asText();
        JsonNode claims = MAPPER.readTree(Base64.getUrlDecoder().decode(accessToken.split("\\.")[1]));
        assertEquals(PUBLIC_REALM, claims.get("iss").asText());

        JsonNode logins = environment.blueNode().admin().get("/master/events?type=LOGIN");
        assertEquals(1, logins.size(), logins.toString());
        assertEquals(CLIENT, logins.get(0).get("ipAddress").asText());

        HttpResponse<String> discovery = send(HttpRequest.newBuilder(publicUri("/realms/master/.well-known/openid-configuration")).GET());
        assertEquals(200, discovery.statusCode(), discovery.body());
        JsonNode configuration = MAPPER.readTree(discovery.body());
        assertEquals(PUBLIC_REALM, configuration.get("issuer").asText());
        assertEquals(PUBLIC_REALM + "/protocol/openid-connect/auth", configuration.get("authorization_endpoint").asText());

        HttpResponse<String> login = send(HttpRequest.newBuilder(publicUri("/realms/master/protocol/openid-connect/auth?response_type=code"
                + "&client_id=security-admin-console&code_challenge_method=S256&code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM&redirect_uri=" + URLEncoder.encode("https://idp.example.org:8443/auth/admin/master/console/",
                        StandardCharsets.UTF_8))).GET());
        assertEquals(200, login.statusCode(), login.headers().map() + login.body());
        assertTrue(login.body().contains("action=\"" + PUBLIC_REALM + "/login-actions/authenticate?"), login.body());
    }

    private static URI publicUri(String path) {
        return URI.create(environment.publicUrl() + path);
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws IOException, InterruptedException {
        TRUSTED_PROXY_HEADERS.forEach(request::header);
        return http.send(request.timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
