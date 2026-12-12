// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What a warning about a hold names of the request (R-PRX-132): its method and endpoint category and, for a recognized endpoint, a fixed path template.
 * Every value is chosen from a fixed list, never copied from the request, so no segment, query, fragment or token reaches the log and none can inject a line.
 */
record HoldContext(String method, String category, String template) {

    static final HoldContext UNKNOWN = new HoldContext("OTHER", "other", null);

    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS");

    private record Endpoint(Pattern pattern, String category, String template) {
    }

    private static final List<Endpoint> ENDPOINTS = List.of(
            new Endpoint(Pattern.compile("/realms/[^/]+/protocol/openid-connect/token"), "token", "/realms/{realm}/protocol/openid-connect/token"),
            new Endpoint(Pattern.compile("/realms/[^/]+/protocol/openid-connect/token/introspect"), "introspection",
                    "/realms/{realm}/protocol/openid-connect/token/introspect"),
            new Endpoint(Pattern.compile("/realms/[^/]+/protocol/openid-connect/revoke"), "revocation", "/realms/{realm}/protocol/openid-connect/revoke"),
            new Endpoint(Pattern.compile("/realms/[^/]+/protocol/openid-connect/logout"), "logout", "/realms/{realm}/protocol/openid-connect/logout"),
            new Endpoint(Pattern.compile("/realms/[^/]+/protocol/saml/?"), "saml", "/realms/{realm}/protocol/saml"),
            new Endpoint(Pattern.compile("/admin/realms/[^/]+/users/[^/]+"), "admin", "/admin/realms/{realm}/users/{id}"),
            new Endpoint(Pattern.compile("/admin/realms/[^/]+/sessions/[^/]+"), "admin", "/admin/realms/{realm}/sessions/{id}"),
            new Endpoint(Pattern.compile("/realms/[^/]+/scim/v2/Users/[^/]+"), "scim", "/realms/{realm}/scim/v2/Users/{id}"));

    /** The context of a request by its method and its raw path, which may still carry a query and a fragment that the result never has. */
    static HoldContext of(String method, String rawPath) {
        String safeMethod = method != null && METHODS.contains(method) ? method : "OTHER";
        if (rawPath != null) {
            int end = rawPath.length();
            for (char stop : new char[] {'?', '#'}) {
                int at = rawPath.indexOf(stop);
                if (at >= 0 && at < end) {
                    end = at;
                }
            }
            String path = rawPath.substring(0, end);
            for (Endpoint endpoint : ENDPOINTS) {
                if (endpoint.pattern.matcher(path).matches()) {
                    return new HoldContext(safeMethod, endpoint.category, endpoint.template);
                }
            }
        }
        return new HoldContext(safeMethod, "other", null);
    }
}
