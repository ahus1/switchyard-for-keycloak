// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

/**
 * A simulated browser and confidential client for the authorization code flow.
 * <p>
 * It does not follow redirects, so tests see every {@code Location} and {@code Set-Cookie}. URLs below the public URL are
 * sent to {@code targetUrl}, which lets tests talk to one node directly while Keycloak renders the public URL.
 * Cookies are kept by name only, ignoring domain, path and the secure flag, because the public host never resolves.
 */
final class Browser {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String publicUrl;
    private final String targetUrl;
    private final HttpClient http;
    private final Map<String, String> cookies = new LinkedHashMap<>();
    private Element loginForm;
    private String scope = "openid";

    Browser(String publicUrl, String targetUrl) {
        this.publicUrl = publicUrl;
        this.targetUrl = targetUrl;
        this.http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    /** Sets the {@code scope} of later authorization requests; the default is {@code openid}. */
    Browser scope(String scope) {
        this.scope = scope;
        return this;
    }

    /** Logs in with the authorization code flow and returns the token response. */
    JsonNode login(String username, String password, String clientSecret) {
        openLoginForm();
        String location = submitLoginForm(username, password);
        String code = codeOf(location);
        if (code == null) {
            throw new IllegalStateException("No code in " + location);
        }
        return redeem(code, clientSecret);
    }

    /** Starts an authorization request and keeps the login form it answers with. */
    void openLoginForm() {
        HttpResponse<String> page = send(HttpRequest.newBuilder(uri(authorizeUrl())).GET());
        if (page.statusCode() != 200) {
            throw new IllegalStateException("Login page returned " + page.statusCode() + ": " + page.body());
        }
        Document document = Jsoup.parse(page.body());
        loginForm = document.selectFirst("form#kc-form-login");
        if (loginForm == null) {
            throw new IllegalStateException("No login form: " + page.body());
        }
    }

    /**
     * Submits the login form that {@link #openLoginForm()} kept and returns the {@code Location} of the redirect.
     * With organizations, the realm asks for the username first and then shows a password form, which this submits too.
     */
    String submitLoginForm(String username, String password) {
        Element current = loginForm;
        loginForm = null;
        HttpResponse<String> submitted = submit(current, username, password);
        if (submitted.statusCode() == 200) {
            Element passwordForm = Jsoup.parse(submitted.body()).selectFirst("form#kc-form-login");
            if (passwordForm != null && passwordForm.selectFirst("input[name=password]") != null) {
                submitted = submit(passwordForm, username, password);
            }
        }
        HttpResponse<String> response = submitted;
        return response.headers().firstValue("Location")
                .orElseThrow(() -> new IllegalStateException("Login returned " + response.statusCode() + ": " + response.body()));
    }

    private HttpResponse<String> submit(Element loginForm, String username, String password) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (Element input : loginForm.select("input[name]")) {
            fields.put(input.attr("name"), input.attr("value"));
        }
        fields.put("username", username);
        fields.put("password", password);
        return send(HttpRequest.newBuilder(uri(loginForm.attr("action")))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form(fields))));
    }

    /** Redeems an authorization code as the confidential client and returns the token response. */
    JsonNode redeem(String code, String clientSecret) {
        return token(Map.of("grant_type", "authorization_code", "code", code, "redirect_uri", SwitchyardEnvironment.REDIRECT_URI), clientSecret);
    }

    /** The value of a cookie this browser holds, or {@code null}. */
    String cookie(String name) {
        return cookies.get(name);
    }

    /**
     * Starts a new authorization request with the cookies of an earlier login and returns the {@code Location} it answers with,
     * which holds the code when Keycloak recognizes the session and shows no login form.
     */
    String authorizeWithSso() {
        HttpResponse<String> response = send(HttpRequest.newBuilder(uri(authorizeUrl())).GET());
        return response.headers().firstValue("Location")
                .orElseThrow(() -> new IllegalStateException("Authorization returned " + response.statusCode() + ": " + response.body()));
    }

    /**
     * Deletes the account of the logged-in user with the application-initiated action {@code delete_account} and confirms it.
     * The action has a maximum authentication age of 0, so Keycloak asks for the credentials again first.
     */
    void deleteAccount(String username, String password) {
        HttpResponse<String> page = send(HttpRequest.newBuilder(uri(authorizeUrl() + "&kc_action=delete_account")).GET());
        Element login = page.statusCode() == 200 ? Jsoup.parse(page.body()).selectFirst("form#kc-form-login") : null;
        if (login != null) {
            page = submit(login, username, password);
        }
        for (int hops = 0; page.statusCode() == 302 && hops < 5; hops++) {
            String location = page.headers().firstValue("Location").orElseThrow();
            page = send(HttpRequest.newBuilder(uri(location)).GET());
        }
        Element confirm = page.statusCode() == 200 ? Jsoup.parse(page.body()).selectFirst("form#kc-deleteaccount-form") : null;
        if (confirm == null) {
            throw new IllegalStateException("Delete account returned " + page.statusCode() + ": " + page.body());
        }
        HttpResponse<String> response = send(HttpRequest.newBuilder(uri(confirm.attr("action")))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("")));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Confirming the deletion returned " + response.statusCode() + ": " + response.body());
        }
    }

    /** Updates the first name of the logged-in user through the account REST API, which emits {@code UPDATE_PROFILE}. */
    void updateFirstName(String accessToken, String firstName) {
        JsonNode account = json(send(HttpRequest.newBuilder(uri(accountUrl())).header("Authorization", "Bearer " + accessToken).header("Accept", "application/json").GET()).body());
        ((ObjectNode) account).put("firstName", firstName);
        HttpResponse<String> response;
        try {
            response = send(HttpRequest.newBuilder(uri(accountUrl()))
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(account))));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (response.statusCode() != 204) {
            throw new IllegalStateException("Account update returned " + response.statusCode() + ": " + response.body());
        }
    }

    private String accountUrl() {
        return publicUrl + "/realms/" + SwitchyardEnvironment.REALM + "/account";
    }

    /** The authorization code in a redirect {@code Location}, or {@code null}. */
    static String codeOf(String location) {
        return query(URI.create(location)).get("code");
    }

    private String authorizeUrl() {
        return publicUrl + "/realms/" + SwitchyardEnvironment.REALM + "/protocol/openid-connect/auth?"
                + form(Map.of("client_id", SwitchyardEnvironment.CLIENT_ID, "redirect_uri", SwitchyardEnvironment.REDIRECT_URI,
                        "response_type", "code", "scope", scope, "state", "s1"));
    }

    JsonNode refresh(String refreshToken, String clientSecret) {
        return token(Map.of("grant_type", "refresh_token", "refresh_token", refreshToken), clientSecret);
    }

    /** Logs out with the refresh token, as a confidential client does on the back channel. */
    void logout(String refreshToken, String clientSecret) {
        HttpResponse<String> response = send(clientRequest("logout", clientSecret)
                .POST(HttpRequest.BodyPublishers.ofString(form(Map.of("refresh_token", refreshToken)))));
        if (response.statusCode() != 204) {
            throw new IllegalStateException("Logout returned " + response.statusCode() + ": " + response.body());
        }
    }

    /** Revokes a refresh token at the token revocation endpoint, which emits {@code REVOKE_GRANT}. */
    void revoke(String refreshToken, String clientSecret) {
        HttpResponse<String> response = send(clientRequest("revoke", clientSecret)
                .POST(HttpRequest.BodyPublishers.ofString(form(Map.of("token", refreshToken, "token_type_hint", "refresh_token")))));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Revocation returned " + response.statusCode() + ": " + response.body());
        }
    }

    /** Revokes the grant of the logged-in user to a client through the account REST API, which emits {@code REVOKE_GRANT}. */
    void revokeConsent(String accessToken, String clientId) {
        HttpResponse<String> response = send(HttpRequest.newBuilder(uri(accountUrl() + "/applications/" + clientId + "/consent"))
                .header("Authorization", "Bearer " + accessToken)
                .header("Accept", "application/json")
                .DELETE());
        if (response.statusCode() != 204) {
            throw new IllegalStateException("Consent revocation returned " + response.statusCode() + ": " + response.body());
        }
    }

    private HttpRequest.Builder clientRequest(String endpoint, String clientSecret) {
        String basic = Base64.getEncoder().encodeToString((SwitchyardEnvironment.CLIENT_ID + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));
        return HttpRequest.newBuilder(uri(publicUrl + "/realms/" + SwitchyardEnvironment.REALM + "/protocol/openid-connect/" + endpoint))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Authorization", "Basic " + basic);
    }

    private JsonNode token(Map<String, String> parameters, String clientSecret) {
        HttpResponse<String> response = send(clientRequest("token", clientSecret).POST(HttpRequest.BodyPublishers.ofString(form(parameters))));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Token request returned " + response.statusCode() + ": " + response.body());
        }
        return json(response.body());
    }

    /** Decodes the claims of a JWT without verifying it. */
    static JsonNode claims(String jwt) {
        return json(new String(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]), StandardCharsets.UTF_8));
    }

    private URI uri(String url) {
        return URI.create(url.startsWith(publicUrl) ? targetUrl + url.substring(publicUrl.length()) : url);
    }

    private HttpResponse<String> send(HttpRequest.Builder request) {
        if (!cookies.isEmpty()) {
            request.header("Cookie", cookies.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).collect(Collectors.joining("; ")));
        }
        try {
            HttpResponse<String> response = http.send(request.timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString());
            for (String header : response.headers().allValues("Set-Cookie")) {
                String[] pair = header.split(";", 2)[0].split("=", 2);
                String value = pair.length > 1 ? pair[1] : "";
                if (value.isEmpty() || header.toLowerCase().contains("max-age=0")) {
                    cookies.remove(pair[0].trim());
                } else {
                    cookies.put(pair[0].trim(), value);
                }
            }
            return response;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static String form(Map<String, String> fields) {
        return fields.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }

    private static Map<String, String> query(URI uri) {
        Map<String, String> result = new LinkedHashMap<>();
        if (uri.getRawQuery() != null) {
            for (String pair : uri.getRawQuery().split("&")) {
                String[] parts = pair.split("=", 2);
                result.put(URLDecoder.decode(parts[0], StandardCharsets.UTF_8), parts.length > 1 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "");
            }
        }
        return result;
    }

    private static JsonNode json(String body) {
        try {
            return MAPPER.readTree(body);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
