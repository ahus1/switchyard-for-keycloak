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
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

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
    private String requestUri;

    private final Map<String, String> cookies = new LinkedHashMap<>();
    private Element loginForm;
    private String scope = "openid";
    private String clientId = SwitchyardEnvironment.CLIENT_ID;
    private String realm = SwitchyardEnvironment.REALM;
    private String newPassword;
    private String kcAction;
    private String otpSecret;
    private String otpCode;
    private String recoveryCode;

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

    /** Sets the client of later authorization and token requests; the default is {@link SwitchyardEnvironment#CLIENT_ID}. */
    Browser client(String clientId) {
        this.clientId = clientId;
        return this;
    }

    /** Sets the pushed authorization request that later authorization requests name instead of their parameters. */
    Browser requestUri(String requestUri) {
        this.requestUri = requestUri;
        return this;
    }

    /** Sets the realm of later requests; the default is {@link SwitchyardEnvironment#REALM}. */
    Browser realm(String realm) {
        this.realm = realm;
        return this;
    }

    /** Sets the password that later logins enter when Keycloak asks the user to update the password; without one, that page throws. */
    Browser newPassword(String newPassword) {
        this.newPassword = newPassword;
        return this;
    }

    /** Sets the application-initiated action that later authorization requests ask for with {@code kc_action}, for example {@code CONFIGURE_TOTP}. */
    Browser kcAction(String kcAction) {
        this.kcAction = kcAction;
        return this;
    }

    /** Sets the secret of the user's OTP credential, from which later logins compute the code; Keycloak uses its UTF-8 bytes. */
    Browser otpSecret(String otpSecret) {
        this.otpSecret = otpSecret;
        return this;
    }

    /** The secret of the OTP credential that the browser set up in Keycloak's required action, or the one set. */
    String otpSecret() {
        return otpSecret;
    }

    /** Sets the OTP code that later logins enter, for example a HOTP code, instead of one computed from the OTP secret. */
    Browser otpCode(String otpCode) {
        this.otpCode = otpCode;
        return this;
    }

    /** Sets the recovery code that later logins enter when Keycloak asks for one. */
    Browser recoveryCode(String recoveryCode) {
        this.recoveryCode = recoveryCode;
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

    /**
     * Logs in until Keycloak asks the user to update the password, a required action, and abandons the login there.
     * Throws if the login ends anywhere else.
     */
    void loginUntilPasswordUpdate(String username, String password) {
        openLoginForm();
        try {
            submitLoginForm(username, password);
        } catch (IllegalStateException e) {
            if (e.getMessage() != null && e.getMessage().contains("kc-passwd-update-form")) {
                return;
            }
            throw e;
        }
        throw new IllegalStateException("Keycloak did not ask to update the password");
    }

    /** Starts an authorization request and keeps the login form it answers with. */
    void openLoginForm() {
        HttpResponse<String> page = send(HttpRequest.newBuilder(uri(authorizeUrl())).GET());
        String location = page.headers().firstValue("Location").orElse("");
        if (page.statusCode() == 302 && location.contains("/login-actions/authenticate")) {
            // 26.8 continues a pushed authorization request on the authentication page
            page = send(HttpRequest.newBuilder(uri(location)).GET());
        }
        if (page.statusCode() != 200) {
            throw new IllegalStateException("Login page returned " + page.statusCode() + ": " + page.headers().firstValue("Location").orElse("") + " "
                    + page.body());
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
     * The pages that follow, an OTP form, a required action and a consent, are submitted as {@link #complete} describes.
     */
    String submitLoginForm(String username, String password) {
        Element current = loginForm;
        loginForm = null;
        return complete(submitCredentials(current, username, password));
    }

    // Submits the login form, and the password form that follows it with organizations.
    private HttpResponse<String> submitCredentials(Element form, String username, String password) {
        HttpResponse<String> submitted = submit(form, username, password);
        if (submitted.statusCode() == 200) {
            Element passwordForm = Jsoup.parse(submitted.body()).selectFirst("form#kc-form-login");
            if (passwordForm != null && passwordForm.selectFirst("input[name=password]") != null) {
                submitted = submit(passwordForm, username, password);
            }
        }
        return submitted;
    }

    /** Starts a device authorization for the client and returns its response with {@code device_code} and {@code verification_uri_complete}. */
    JsonNode deviceAuthorization(String clientSecret) {
        HttpResponse<String> response = send(clientRequest("auth/device", clientSecret)
                .POST(HttpRequest.BodyPublishers.ofString(form(Map.of("scope", scope)))));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Device authorization returned " + response.statusCode() + ": " + response.body());
        }
        return json(response.body());
    }

    /** Opens the verification URI with the user code, logs in and approves the device, ending on Keycloak's success page. */
    void approveDevice(String verificationUriComplete, String username, String password) {
        HttpResponse<String> response = send(HttpRequest.newBuilder(uri(verificationUriComplete)).GET());
        for (int hops = 0; hops < 10 && response.headers().firstValue("Location").isPresent(); hops++) {
            response = send(HttpRequest.newBuilder(uri(response.uri().resolve(response.headers().firstValue("Location").get()).toString())).GET());
        }
        Element login = response.statusCode() == 200 ? Jsoup.parse(response.body()).selectFirst("form#kc-form-login") : null;
        if (login == null) {
            throw new IllegalStateException("No login form for the device: " + response.statusCode() + ": " + response.body());
        }
        complete(submitCredentials(login, username, password), true);
    }

    /** Polls the token endpoint once for a device code. */
    JsonNode pollDevice(String deviceCode, String clientSecret) {
        return token(Map.of("grant_type", "urn:ietf:params:oauth:grant-type:device_code", "device_code", deviceCode), clientSecret);
    }

    /** Starts a CIBA authentication request for the user, which Keycloak sends to its HTTP authentication channel. */
    JsonNode cibaAuthentication(String loginHint, String clientSecret) {
        HttpResponse<String> response = send(clientRequest("ext/ciba/auth", clientSecret)
                .POST(HttpRequest.BodyPublishers.ofString(form(Map.of("scope", scope, "login_hint", loginHint)))));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("CIBA authentication returned " + response.statusCode() + ": " + response.body());
        }
        return json(response.body());
    }

    /** Approves a CIBA authentication request at the callback endpoint with the bearer token that the authentication channel received. */
    void approveCiba(String channelToken) {
        HttpResponse<String> response = send(HttpRequest.newBuilder(uri(publicUrl + "/realms/" + realm + "/protocol/openid-connect/ext/ciba/auth/callback"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + channelToken)
                .POST(HttpRequest.BodyPublishers.ofString("{\"status\":\"SUCCEED\"}")));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("CIBA callback returned " + response.statusCode() + ": " + response.body());
        }
    }

    /** Polls the token endpoint once for a CIBA authentication request. */
    JsonNode pollCiba(String authReqId, String clientSecret) {
        return token(Map.of("grant_type", "urn:openid:params:grant-type:ciba", "auth_req_id", authReqId), clientSecret);
    }

    /** A GET of a path below the public URL with a bearer token, such as the userinfo endpoint or the admin API. */
    JsonNode bearerGet(String path, String accessToken) {
        HttpResponse<String> response = send(HttpRequest.newBuilder(uri(publicUrl + path)).header("Authorization", "Bearer " + accessToken).GET());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("GET " + path + " returned " + response.statusCode() + ": " + response.body());
        }
        return json(response.body());
    }

    private String complete(HttpResponse<String> response) {
        return complete(response, false);
    }

    /**
     * Follows Keycloak's pages until it redirects to the client and returns that {@code Location}.
     * It enters the OTP code or the recovery code, sets up OTP with a code from the page's secret, enters the new password if one is set, submits a required action's form with its values unchanged, and grants a consent.
     * A recovery code that Keycloak asks for again was rejected, which throws.
     * With {@code untilPage}, a page without any of these forms ends it too, as the device flow ends on a page, and it returns {@code null}.
     */
    private String complete(HttpResponse<String> response, boolean untilPage) {
        boolean recoveryCodeEntered = false;
        boolean otpCodeEntered = false;
        String lastPage = null;
        for (int hops = 0; hops < 10; hops++) {
            String location = response.headers().firstValue("Location").orElse(null);
            if (location != null) {
                if (location.startsWith(SwitchyardEnvironment.REDIRECT_URI)) {
                    return location;
                }
                response = send(HttpRequest.newBuilder(uri(response.uri().resolve(location).toString())).GET());
                continue;
            }
            Document page = response.statusCode() == 200 ? Jsoup.parse(response.body()) : null;
            Element form = null;
            Map<String, String> extra = new LinkedHashMap<>();
            if (page != null && (form = page.selectFirst("form#kc-otp-login-form")) != null) {
                if (otpCode != null) {
                    if (otpCodeEntered) {
                        throw new IllegalStateException("Keycloak rejected the OTP code");
                    }
                    otpCodeEntered = true;
                    extra.put("otp", otpCode);
                } else if (otpSecret == null) {
                    throw new IllegalStateException("Keycloak asks for an OTP code, and the browser has no OTP secret");
                } else {
                    extra.put("otp", totp(otpSecret, System.currentTimeMillis()));
                }
            } else if (page != null && (form = page.selectFirst("form#kc-totp-settings-form")) != null) {
                otpSecret = form.selectFirst("input[name=totpSecret]").attr("value");
                extra.put("totp", totp(otpSecret, System.currentTimeMillis()));
                extra.put("userLabel", "Switchyard");
            } else if (page != null && newPassword != null && (form = page.selectFirst("form#kc-passwd-update-form")) != null) {
                extra.put("password-new", newPassword);
                extra.put("password-confirm", newPassword);
            } else if (page != null && (form = page.selectFirst("form:has(input[name=recoveryCodeInput])")) != null) {
                if (recoveryCode == null || recoveryCodeEntered) {
                    throw new IllegalStateException(recoveryCode == null ? "Keycloak asks for a recovery code, and the browser has none"
                            : "Keycloak rejected the recovery code");
                }
                recoveryCodeEntered = true;
                extra.put("recoveryCodeInput", recoveryCode);
            } else if (page != null && (form = page.selectFirst("form#kc-update-profile-form")) == null) {
                // the consent form carries "code" up to 26.8 and "session_code" on the Keycloak nightly
                form = page.selectFirst("form:has(input[name=code]):has([name=accept]), form:has(input[name=session_code]):has([name=accept])");
                extra.put("accept", "Yes");
            }
            if (form == null && untilPage && page != null && page.selectFirst("form") == null) {
                return null;
            }
            if (form == null) {
                HttpResponse<String> unexpected = response;
                throw new IllegalStateException("Login returned " + unexpected.statusCode() + ": " + unexpected.body());
            }
            Map<String, String> fields = fields(form);
            fields.putAll(extra);
            lastPage = page.title() + " " + form.id() + " " + page.select(".kc-feedback-text, [id^=input-error]").text();
            response = send(HttpRequest.newBuilder(uri(response.uri().resolve(form.attr("action")).toString()))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form(fields))));
        }
        throw new IllegalStateException("Login did not redirect to the client after 10 pages, the last one: " + lastPage);
    }

    // The values of a form's named fields, without its buttons.
    private static Map<String, String> fields(Element form) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (Element input : form.select("input[name]:not([type=submit]):not([type=button])")) {
            fields.put(input.attr("name"), input.attr("value"));
        }
        return fields;
    }

    /** The period of the TOTP codes at a time. */
    static long period(long millis) {
        return millis / 30_000;
    }

    /**
     * A TOTP code of the current period or one of the next two, which the test realms' look-around window of 3 accepts, that no earlier login used.
     * Switchyard replicates the used codes ({@code SINGLE_USE_PUT}), so each login on either cluster needs a code of a period of its own; the wider
     * window gives three logins their codes without waiting for the next period.
     */
    static String unusedTotp(String secret, Set<Long> usedPeriods) {
        while (true) {
            long now = System.currentTimeMillis();
            for (long candidate = period(now); candidate <= period(now) + 2; candidate++) {
                if (usedPeriods.add(candidate)) {
                    return totp(secret, candidate * 30_000);
                }
            }
            try {
                Thread.sleep(30_000 - now % 30_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }

    /** The TOTP code (RFC 6238, HmacSHA1, 6 digits, 30 seconds) of a secret's UTF-8 bytes at a time, as Keycloak's default OTP policy computes it. */
    static String totp(String secret, long millis) {
        return hotp(secret, millis / 1000 / 30);
    }

    /** The HOTP code (RFC 4226, HmacSHA1, 6 digits) of a secret's UTF-8 bytes at a counter, as Keycloak's default OTP policy computes it. */
    static String hotp(String secret, long counter) {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
            byte[] hash = mac.doFinal(ByteBuffer.allocate(Long.BYTES).putLong(counter).array());
            int offset = hash[hash.length - 1] & 0xf;
            int binary = ((hash[offset] & 0x7f) << 24) | ((hash[offset + 1] & 0xff) << 16) | ((hash[offset + 2] & 0xff) << 8) | (hash[offset + 3] & 0xff);
            return String.format("%06d", binary % 1_000_000);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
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
     * A consent page for scopes not granted yet is granted.
     */
    String authorizeWithSso() {
        return complete(send(HttpRequest.newBuilder(uri(authorizeUrl())).GET()));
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

    /** Removes a credential of the logged-in user through the account REST API, which emits {@code REMOVE_CREDENTIAL}. */
    void removeCredential(String accessToken, String credentialId) {
        HttpResponse<String> response = send(HttpRequest.newBuilder(uri(accountUrl() + "/credentials/" + credentialId))
                .header("Authorization", "Bearer " + accessToken)
                .header("Accept", "application/json")
                .DELETE());
        if (response.statusCode() != 204) {
            throw new IllegalStateException("Credential removal returned " + response.statusCode() + ": " + response.body());
        }
    }

    /**
     * Opens the IdP-initiated SSO URL of a SAML client with the cookies of an earlier login and returns the XML of the
     * {@code SAMLResponse} that Keycloak's auto-post form holds.
     */
    String samlIdpInitiated(String urlName) {
        HttpResponse<String> response = send(HttpRequest.newBuilder(uri(samlUrl() + "/clients/" + urlName)).GET());
        for (int hops = 0; response.statusCode() == 302 && hops < 5; hops++) {
            String location = response.uri().resolve(response.headers().firstValue("Location").orElseThrow()).toString();
            response = send(HttpRequest.newBuilder(uri(location)).GET());
        }
        Element value = response.statusCode() == 200 ? Jsoup.parse(response.body()).selectFirst("input[name=SAMLResponse]") : null;
        if (value == null) {
            throw new IllegalStateException("IdP-initiated SSO returned " + response.statusCode() + ": " + response.body());
        }
        return new String(Base64.getDecoder().decode(value.attr("value")), StandardCharsets.UTF_8);
    }

    /** Posts a SAML message with the POST binding to the realm's SAML endpoint, without following a redirect. */
    HttpResponse<String> samlPost(String parameter, String xml) {
        String encoded = Base64.getEncoder().encodeToString(xml.getBytes(StandardCharsets.UTF_8));
        return send(HttpRequest.newBuilder(uri(samlUrl()))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form(Map.of(parameter, encoded)))));
    }

    /** Sends a SAML message with the redirect binding, deflated in the query, to the realm's SAML endpoint, without following a redirect. */
    HttpResponse<String> samlRedirect(String parameter, String xml) {
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        deflater.setInput(xml.getBytes(StandardCharsets.UTF_8));
        deflater.finish();
        byte[] buffer = new byte[64 * 1024];
        int length = deflater.deflate(buffer);
        deflater.end();
        String encoded = Base64.getEncoder().encodeToString(Arrays.copyOf(buffer, length));
        return send(HttpRequest.newBuilder(uri(samlUrl() + "?" + form(Map.of(parameter, encoded)))).GET());
    }

    /** The XML of a SAML message that a redirect {@code Location} carries with the redirect binding, deflated. */
    static String samlRedirectMessage(String location, String parameter) {
        byte[] deflated = Base64.getDecoder().decode(query(URI.create(location)).get(parameter));
        Inflater inflater = new Inflater(true);
        inflater.setInput(deflated);
        byte[] buffer = new byte[64 * 1024];
        try {
            int length = inflater.inflate(buffer);
            return new String(buffer, 0, length, StandardCharsets.UTF_8);
        } catch (DataFormatException e) {
            throw new IllegalStateException(e);
        } finally {
            inflater.end();
        }
    }

    private String samlUrl() {
        return publicUrl + "/realms/" + realm + "/protocol/saml";
    }

    private String accountUrl() {
        return publicUrl + "/realms/" + realm + "/account";
    }

    /** The authorization code in a redirect {@code Location}, or {@code null}. */
    static String codeOf(String location) {
        return query(URI.create(location)).get("code");
    }

    private String authorizeUrl() {
        if (requestUri != null) {
            return publicUrl + "/realms/" + realm + "/protocol/openid-connect/auth?" + form(Map.of("client_id", clientId, "request_uri", requestUri));
        }
        return publicUrl + "/realms/" + realm + "/protocol/openid-connect/auth?"
                + form(Map.of("client_id", clientId, "redirect_uri", SwitchyardEnvironment.REDIRECT_URI,
                        "response_type", "code", "scope", scope, "state", "s1"))
                + (kcAction == null ? "" : "&kc_action=" + kcAction);
    }

    /** Requests a token for the client's service account with the client credentials grant. */
    JsonNode clientCredentials(String clientSecret) {
        return token(Map.of("grant_type", "client_credentials"), clientSecret);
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

    /** Opens the logout endpoint without an ID token hint and returns the form of the confirmation page that Keycloak shows. */
    Element openLogoutConfirmation() {
        HttpResponse<String> page = send(HttpRequest.newBuilder(uri(publicUrl + "/realms/" + realm + "/protocol/openid-connect/logout?client_id=" + clientId)).GET());
        Element form = page.statusCode() == 200 ? Jsoup.parse(page.body()).selectFirst("form[action*=logout-confirm]") : null;
        if (form == null) {
            throw new IllegalStateException("No logout confirmation: " + page.statusCode() + ": " + page.body());
        }
        return form;
    }

    /** Confirms a logout with the form of its confirmation page. */
    HttpResponse<String> confirmLogout(Element form) {
        Map<String, String> fields = fields(form);
        fields.put("confirmLogout", "Logout");
        return send(HttpRequest.newBuilder(uri(URI.create(publicUrl + "/").resolve(form.attr("action")).toString()))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form(fields))));
    }

    /** Revokes a refresh token at the token revocation endpoint, which emits {@code REVOKE_GRANT}. */
    void revoke(String refreshToken, String clientSecret) {
        HttpResponse<String> response = send(clientRequest("revoke", clientSecret)
                .POST(HttpRequest.BodyPublishers.ofString(form(Map.of("token", refreshToken, "token_type_hint", "refresh_token")))));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Revocation returned " + response.statusCode() + ": " + response.body());
        }
    }

    /** Revokes an access token at the token revocation endpoint, which adds its ID to the revoked tokens. */
    void revokeAccessToken(String accessToken, String clientSecret) {
        HttpResponse<String> response = send(clientRequest("revoke", clientSecret)
                .POST(HttpRequest.BodyPublishers.ofString(form(Map.of("token", accessToken, "token_type_hint", "access_token")))));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Revocation returned " + response.statusCode() + ": " + response.body());
        }
    }

    /** Whether the token introspection endpoint reports the token active. */
    boolean active(String token, String clientSecret) {
        HttpResponse<String> response = send(clientRequest("token/introspect", clientSecret)
                .POST(HttpRequest.BodyPublishers.ofString(form(Map.of("token", token)))));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Introspection returned " + response.statusCode() + ": " + response.body());
        }
        return json(response.body()).path("active").asBoolean();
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

    /** Ends the user's sessions of one application in the account console, new in 26.8.0. */
    void endApplicationSessions(String accessToken, String clientId) {
        HttpResponse<String> response = send(HttpRequest.newBuilder(uri(accountUrl() + "/applications/" + clientId + "/sessions"))
                .header("Authorization", "Bearer " + accessToken)
                .header("Accept", "application/json")
                .DELETE());
        if (response.statusCode() != 204) {
            throw new IllegalStateException("Ending the application's sessions returned " + response.statusCode() + ": " + response.body());
        }
    }

    private HttpRequest.Builder clientRequest(String endpoint, String clientSecret) {
        String basic = Base64.getEncoder().encodeToString((clientId + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));
        return HttpRequest.newBuilder(uri(publicUrl + "/realms/" + realm + "/protocol/openid-connect/" + endpoint))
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
                if (value.isEmpty() || header.toLowerCase(Locale.ROOT).contains("max-age=0")) {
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
