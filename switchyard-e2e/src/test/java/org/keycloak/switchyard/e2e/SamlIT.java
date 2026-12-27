// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.clients;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * SAML across a switch and a rollback (R-SML-1, R-SML-2, scenario step 10): SAML sessions continue on the other cluster,
 * and while draining, an application's {@code LogoutResponse} reaches the cluster that runs the single logout, by the
 * {@code AUTH_SESSION_ID} marker, so the logout chain completes; after draining, the other cluster continues it from the
 * replicated logout state (R-SML-3).
 * Back-channel logout by {@code SessionIndex} is not covered, as Keycloak 26.8 accepts it only with a client signature.
 */
class SamlIT {

    static final String CLIENT_A = "switchyard-saml-a";
    private static final String CLIENT_B = "switchyard-saml-b";
    private static final Pattern SESSION_INDEX = Pattern.compile("SessionIndex=\"([^\"]+)\"");
    private static final Pattern ID = Pattern.compile("\\sID=\"([^\"]+)\"");

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    @Test
    void aSingleLogoutOpenAsTheRollbackStartsCompletesOnTheClusterThatRunsIt() {
        ControllerNode controller = environment.controller();
        try {
            OpenLogout logout = startLogoutOnGreen();

            controller.cutover("BLUE", Duration.ofMinutes(10));
            assertEquals("DRAINING_TO_BLUE", controller.status().get("mode").asText());
            HttpResponse<String> toA = logout.browser().samlPost("SAMLResponse", logoutResponse(CLIENT_B, id(logout.requestToB())));
            String locationA = toA.headers().firstValue("Location").orElse("");
            assertEquals(302, toA.statusCode(), "GREEN, which alone knows the logout's progress, answers: " + toA.body());
            assertTrue(locationA.startsWith("https://saml-a.example/logout?SAMLResponse="), "GREEN answers client a: " + locationA);

            controller.cutover("BLUE");
            awaitDelivered();
            assertSessionGone(logout);
        } finally {
            backToBlue(controller);
        }
    }

    /** R-SML-3: the user session's logout state and notes reach BLUE, so BLUE continues the logout that GREEN started. */
    @Test
    void aSingleLogoutStillOpenAfterTheRollbackCompletesOnTheOtherCluster() {
        ControllerNode controller = environment.controller();
        try {
            OpenLogout logout = startLogoutOnGreen();

            controller.cutover("BLUE");
            HttpResponse<String> toB = logout.browser().samlPost("SAMLResponse", logoutResponse(CLIENT_B, id(logout.requestToB())));
            String locationB = toB.headers().firstValue("Location").orElse("");
            assertEquals(302, toB.statusCode(), "BLUE continues the logout: " + toB.body());
            assertTrue(locationB.startsWith("https://saml-b.example/logout?"),
                    "BLUE, without GREEN's logout session, asks client b once more: " + locationB);

            HttpResponse<String> toA = logout.browser().samlPost("SAMLResponse",
                    logoutResponse(CLIENT_B, id(Browser.samlRedirectMessage(locationB, "SAMLRequest"))));
            String locationA = toA.headers().firstValue("Location").orElse("");
            assertEquals(302, toA.statusCode(), toA.body());
            assertTrue(locationA.startsWith("https://saml-a.example/logout?SAMLResponse="),
                    "BLUE answers client a, which started the logout, from the user session's notes: " + locationA);

            awaitDelivered();
            assertSessionGone(logout);
        } finally {
            backToBlue(controller);
        }
    }

    private record OpenLogout(Browser browser, TestUser user, String sid, String requestToB) {
    }

    /**
     * Logs in on BLUE to both SAML clients, switches to GREEN and starts a single logout from client a there, which
     * GREEN redirects to client b.
     */
    private static OpenLogout startLogoutOnGreen() {
        ProxyNode proxy = environment.proxy();
        ControllerNode controller = environment.controller();
        TestUser user = createUser(environment.blueNode());
        Browser browser = new Browser(proxy.publicUrl(), proxy.publicUrl());
        String sid = Browser.claims(browser.login(user.username(), user.password(), environment.secrets().clientSecret())
                .get("refresh_token").asText()).get("sid").asText();
        assertTrue(sessionIndex(browser.samlIdpInitiated("saml-a")).startsWith(sid + "::"), "the SAML session of client a on BLUE");
        assertTrue(sessionIndex(browser.samlIdpInitiated("saml-b")).startsWith(sid + "::"), "the SAML session of client b on BLUE");
        awaitDelivered();

        controller.cutover("GREEN");
        assertTrue(sessionIndex(browser.samlIdpInitiated("saml-a")).startsWith(sid + "::"), "GREEN continues the SAML session without a login");
        awaitDelivered();
        assertTrue(clients(environment.greenNode(), user.id(), sid).containsAll(List.of(CLIENT_A, CLIENT_B)),
                "the session on GREEN holds both SAML clients: " + clients(environment.greenNode(), user.id(), sid));

        HttpResponse<String> toB = browser.samlRedirect("SAMLRequest", logoutRequest(CLIENT_A, user.username()));
        String locationB = toB.headers().firstValue("Location").orElse("");
        assertEquals(302, toB.statusCode(), toB.body());
        assertTrue(locationB.startsWith("https://saml-b.example/logout?"), "GREEN asks client b to log out: " + locationB);
        assertTrue(browser.cookie("AUTH_SESSION_ID").endsWith("~sy-green"), "the logout's cookie names GREEN: " + browser.cookie("AUTH_SESSION_ID"));
        awaitDelivered();
        return new OpenLogout(browser, user, sid, Browser.samlRedirectMessage(locationB, "SAMLRequest"));
    }

    private static void assertSessionGone(OpenLogout logout) {
        assertNull(session(environment.greenNode(), logout.user().id(), logout.sid()), "the session is gone on GREEN");
        assertNull(session(environment.blueNode(), logout.user().id(), logout.sid()), "the session is gone on BLUE");
    }

    private static void backToBlue(ControllerNode controller) {
        if (!"BLUE".equals(controller.status().get("mode").asText())) {
            controller.cutover("BLUE");
        }
    }

    private static String sessionIndex(String response) {
        Matcher matcher = SESSION_INDEX.matcher(response);
        assertTrue(matcher.find(), "a SessionIndex in " + response);
        return matcher.group(1);
    }

    private static String id(String message) {
        Matcher matcher = ID.matcher(message);
        assertTrue(matcher.find(), "an ID in " + message);
        assertNotNull(matcher.group(1));
        return matcher.group(1);
    }

    static String logoutRequest(String issuer, String username) {
        return "<samlp:LogoutRequest xmlns:samlp=\"urn:oasis:names:tc:SAML:2.0:protocol\" xmlns:saml=\"urn:oasis:names:tc:SAML:2.0:assertion\""
                + " ID=\"_" + UUID.randomUUID() + "\" Version=\"2.0\" IssueInstant=\"" + Instant.now() + "\">"
                + "<saml:Issuer>" + issuer + "</saml:Issuer>"
                + "<saml:NameID>" + username + "</saml:NameID>"
                + "</samlp:LogoutRequest>";
    }

    private static String logoutResponse(String issuer, String inResponseTo) {
        return "<samlp:LogoutResponse xmlns:samlp=\"urn:oasis:names:tc:SAML:2.0:protocol\" xmlns:saml=\"urn:oasis:names:tc:SAML:2.0:assertion\""
                + " ID=\"_" + UUID.randomUUID() + "\" Version=\"2.0\" IssueInstant=\"" + Instant.now() + "\" InResponseTo=\"" + inResponseTo + "\">"
                + "<saml:Issuer>" + issuer + "</saml:Issuer>"
                + "<samlp:Status><samlp:StatusCode Value=\"urn:oasis:names:tc:SAML:2.0:status:Success\"/></samlp:Status>"
                + "</samlp:LogoutResponse>";
    }
}
