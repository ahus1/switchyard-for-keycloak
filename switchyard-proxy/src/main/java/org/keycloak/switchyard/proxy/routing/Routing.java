// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.util.regex.Pattern;

import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.Mode;

/**
 * Chooses the cluster for one public request (R-PRX-2, R-PRX-7).
 * The mode is passed in, so it is read once per request by the caller (R-PRX-14).
 */
public final class Routing {

    private static final Pattern FLOW_CONTINUATION = Pattern.compile("/realms/[^/]+/(?:login-actions|broker)/");
    private static final Pattern LOGOUT_CONFIRM = Pattern.compile("/realms/[^/]+/protocol/openid-connect/logout/logout-confirm/?");
    private static final Pattern SAML_PATH = Pattern.compile("/realms/[^/]+/protocol/saml/?");

    private Routing() {
    }

    /** The cluster that serves requests without a marker: the drained-to cluster while draining. */
    public static ClusterName defaultCluster(Mode mode) {
        return switch (mode) {
            case BLUE, DRAINING_TO_BLUE -> ClusterName.BLUE;
            case GREEN, DRAINING_TO_GREEN -> ClusterName.GREEN;
        };
    }

    /**
     * While draining, a request goes to the drained-from cluster when it continues a flow that cluster started, otherwise to the
     * drained-to cluster (R-PRX-7): a token request whose code marker names it, or a flow continuation request whose
     * {@code AUTH_SESSION_ID} marker names it.
     * A SAML {@code LogoutResponse} continues the single logout that the cluster started, so it is a flow continuation too (D-182),
     * as is the confirmation of an OIDC logout (D-183).
     * The cookie outlives the flow, so it doesn't pin requests that start a new flow, such as the authorization endpoint.
     * Markers are ignored in the other modes.
     * In the closing step nothing goes to the drained-from cluster, also not a request that a marker pins there (R-PRX-44).
     *
     * @param path the request path
     * @param cookieMarker the cluster named by the {@code AUTH_SESSION_ID} marker, or {@code null}
     * @param codeMarker the cluster named by the code marker of a token request, or {@code null}
     */
    static ClusterName route(Mode mode, String path, ClusterName cookieMarker, ClusterName codeMarker) {
        return route(mode, false, path, cookieMarker, codeMarker);
    }

    /** As above, and {@code closing} tells that the drain's time has passed. */
    static ClusterName route(Mode mode, boolean closing, String path, ClusterName cookieMarker, ClusterName codeMarker) {
        return route(mode, closing, path, false, cookieMarker, codeMarker);
    }

    /** As above, and {@code samlResponse} tells that the request carries a {@code SAMLResponse} parameter, in its query or its form. */
    static ClusterName route(Mode mode, boolean closing, String path, boolean samlResponse, ClusterName cookieMarker, ClusterName codeMarker) {
        ClusterName drainedTo = defaultCluster(mode);
        if (closing) {
            return drainedTo;
        }
        boolean draining = mode == Mode.DRAINING_TO_GREEN || mode == Mode.DRAINING_TO_BLUE;
        boolean pinnedByCookie = cookieMarker != null && cookieMarker != drainedTo && continuesFlow(path, samlResponse);
        if (draining && (pinnedByCookie || codeMarker != null && codeMarker != drainedTo)) {
            return drainedTo == ClusterName.BLUE ? ClusterName.GREEN : ClusterName.BLUE;
        }
        return drainedTo;
    }

    /**
     * Login forms, required actions and flow restarts below {@code login-actions}, returns from identity providers below {@code broker},
     * and the confirmation of an OIDC logout, which needs the logout's authentication session.
     */
    static boolean continuesFlow(String path) {
        return path != null && (FLOW_CONTINUATION.matcher(path).lookingAt() || LOGOUT_CONFIRM.matcher(path).matches());
    }

    /**
     * As above, and a request to the SAML endpoint with a {@code SAMLResponse}, which Keycloak receives there only as a {@code LogoutResponse}
     * of a single logout.
     */
    static boolean continuesFlow(String path, boolean samlResponse) {
        return continuesFlow(path) || samlResponse && isSamlEndpoint(path);
    }

    /** The SAML endpoint of a realm, which receives SAML requests and responses with every binding. */
    static boolean isSamlEndpoint(String path) {
        return path != null && SAML_PATH.matcher(path).matches();
    }
}
