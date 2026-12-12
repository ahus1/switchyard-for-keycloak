// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import org.keycloak.switchyard.proxy.common.Mode;

/**
 * What a proxy's applied snapshot enforces, as the controller knows it from the proxy's own poll (feature 027, R-STA-35, R-STA-38, R-CFG-20): the mode, whether writes are frozen,
 * and the validated custom rules with their hash.
 * It is read together with the applied version and the in-flight counts, so it describes the very snapshot that version names.
 * {@code rulesHash} is absent without custom rules; {@code rules} is absent without custom rules and while the controller has not received the text for a changed hash.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AppliedState(Mode mode, boolean frozen, String rulesHash, String rules) {

    private static final int MAX_HASH_LENGTH = 128;

    public AppliedState {
        Objects.requireNonNull(mode);
        if (rules != null && rulesHash == null) {
            throw new IllegalArgumentException("The rules come with their hash");
        }
    }

    /** The same state without the rules' text, as a proxy sends it once the controller has the text of that hash. */
    public AppliedState withoutRules() {
        return rules == null ? this : new AppliedState(mode, frozen, rulesHash, null);
    }

    /**
     * Reads the {@code applied} member of a poll: {@code null} when the proxy applied nothing.
     *
     * @throws IllegalArgumentException when the member is not an object with a known mode, a boolean freeze and, if present, a textual hash of at most 128 characters and textual rules
     *                                  of at most {@link ControllerProtocol#MAX_RULES_BYTES} UTF-8 bytes that come with that hash
     */
    public static AppliedState fromJson(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        JsonNode mode = node.path("mode");
        JsonNode frozen = node.path("frozen");
        JsonNode hash = node.path("rulesHash");
        JsonNode rules = node.path("rules");
        if (!node.isObject() || !mode.isTextual() || !frozen.isBoolean() || !(hash.isMissingNode() || hash.isTextual()) || !(rules.isMissingNode() || rules.isTextual())) {
            throw new IllegalArgumentException("The applied state is malformed");
        }
        if (hash.isTextual() && hash.asText().length() > MAX_HASH_LENGTH
                || rules.isTextual() && rules.asText().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > ControllerProtocol.MAX_RULES_BYTES) {
            throw new IllegalArgumentException("The applied state is too large");
        }
        try {
            return new AppliedState(Mode.valueOf(mode.asText()), frozen.asBoolean(), hash.isMissingNode() ? null : hash.asText(), rules.isMissingNode() ? null : rules.asText());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("The applied state is malformed", e);
        }
    }
}
