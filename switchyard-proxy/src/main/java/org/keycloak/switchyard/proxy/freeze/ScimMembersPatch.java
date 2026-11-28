// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.freeze;

import java.io.IOException;
import java.util.Iterator;
import java.util.Locale;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Decides the SCIM exception of R-PRX-55, D-198: a {@code PATCH} of {@code /realms/{realm}/scim/v2/Groups/{id}} that changes only the group's members,
 * which Switchyard replicates with the users, is open; any other is frozen.
 */
final class ScimMembersPatch {

    /** The largest body the proxy reads for this decision; a larger one is frozen. */
    static final int MAX_BODY_BYTES = 1024 * 1024;

    private static final String GROUP_SCHEMA_PREFIX = "urn:ietf:params:scim:schemas:core:2.0:group:";
    private static final String MEMBERS = "members";
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION.mappedFeature());

    private ScimMembersPatch() {
    }

    /**
     * Whether the body is a patch whose every operation changes only the members.
     *
     * @param body the bytes read, at most {@link #MAX_BODY_BYTES} plus any more the caller saw
     * @param contentEncoding the request's {@code Content-Encoding}, or {@code null}; anything but {@code identity} is frozen
     */
    static boolean isMembersOnly(byte[] body, String contentEncoding) {
        if (body == null || body.length > MAX_BODY_BYTES) {
            return false;
        }
        if (contentEncoding != null && !contentEncoding.isBlank() && !"identity".equalsIgnoreCase(contentEncoding.strip())) {
            return false;
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(body);
        } catch (IOException e) {
            return false;
        }
        if (root == null || !root.isObject()) {
            return false;
        }
        JsonNode operations = root.get("Operations");
        if (operations == null || !operations.isArray() || operations.isEmpty()) {
            return false;
        }
        for (JsonNode operation : operations) {
            if (!operation.isObject() || !isMembersOperation(operation)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isMembersOperation(JsonNode operation) {
        JsonNode path = operation.get("path");
        if (path != null && !path.isNull()) {
            return path.isTextual() && namesMembers(path.asText());
        }
        JsonNode value = operation.get("value");
        if (value == null || !value.isObject() || value.isEmpty()) {
            return false;
        }
        for (Iterator<String> names = value.fieldNames(); names.hasNext();) {
            if (!MEMBERS.equals(names.next().toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        return true;
    }

    private static boolean namesMembers(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.startsWith(GROUP_SCHEMA_PREFIX)) {
            lower = lower.substring(GROUP_SCHEMA_PREFIX.length());
        }
        if (!lower.startsWith(MEMBERS)) {
            return false;
        }
        return lower.length() == MEMBERS.length() || lower.charAt(MEMBERS.length()) == '[' || lower.charAt(MEMBERS.length()) == '.';
    }
}
