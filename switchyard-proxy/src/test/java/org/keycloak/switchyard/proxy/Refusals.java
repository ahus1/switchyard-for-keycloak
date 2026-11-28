package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpResponse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.keycloak.switchyard.proxy.common.StatusCode;

/** Reads the JSON body of a 409 or 503 refusal, which names the code, the reason and the next step (R-STA-14, R-STA-15). */
public final class Refusals {

    private Refusals() {
    }

    public static void assertRefusal(HttpResponse<String> response, int status, StatusCode code, String reason, String next) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("application/json"), response.headers().toString());
        JsonNode body = new ObjectMapper().readTree(response.body());
        assertEquals(code.name(), body.path("code").asText(), response.body());
        assertTrue(body.path("reason").asText().contains(reason), response.body());
        assertTrue(body.path("next").asText().contains(next), response.body());
        assertFalse(body.path("next").asText().isBlank(), response.body());
    }
}
