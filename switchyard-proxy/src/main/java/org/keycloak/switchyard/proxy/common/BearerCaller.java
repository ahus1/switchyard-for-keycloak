// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import java.util.Base64;
import java.util.Optional;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.keycloak.switchyard.common.LogValues;

/**
 * Names the caller of a write in a log line from the unverified payload of a bearer JWT, as the hold reads tokens (R-LOG-6, D-203):
 * only {@code azp} and {@code sid}, each cut and escaped; neither the token nor any other claim is logged.
 */
public final class BearerCaller {

    public static final int MAX_HEADER_CHARS = 16 * 1024;
    static final int MAX_VALUE_CHARS = 64;
    private static final String SCHEME = "Bearer ";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private BearerCaller() {
    }

    /** {@code caller={"azp":…,"sid":…,"verified":false}}, an absent claim written as {@code null}; empty for anything but a JWT of three parts with one of the claims. */
    public static Optional<String> of(String authorization) {
        if (authorization == null || authorization.length() > MAX_HEADER_CHARS || !authorization.regionMatches(true, 0, SCHEME, 0, SCHEME.length())) {
            return Optional.empty();
        }
        String[] parts = authorization.substring(SCHEME.length()).strip().split("\\.", -1);
        if (parts.length != 3) {
            return Optional.empty();
        }
        try {
            JsonNode payload = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[1]));
            String azp = payload.path("azp").isTextual() ? payload.get("azp").asText() : null;
            String sid = payload.path("sid").isTextual() ? payload.get("sid").asText() : null;
            if (azp == null && sid == null) {
                return Optional.empty();
            }
            return Optional.of("caller={\"azp\":" + LogValues.quote(azp, MAX_VALUE_CHARS) + ",\"sid\":" + LogValues.quote(sid, MAX_VALUE_CHARS)
                    + ",\"verified\":false}");
        } catch (Exception e) {
            return Optional.empty();
        }
    }
}
