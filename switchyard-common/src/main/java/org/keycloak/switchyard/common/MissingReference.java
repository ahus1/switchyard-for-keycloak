// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.Locale;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * An object that an item names and that the target lacks, so the source retries the item's group (R-APL-7, R-SPI-127, R-WIRE-20).
 *
 * @param kind the kind of the missing object
 * @param name the missing object's name or ID, as the item names it
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record MissingReference(Kind kind, String name) {

    public enum Kind {
        USER,
        REALM_ROLE,
        CLIENT,
        CLIENT_ROLE,
        GROUP,
        ORGANIZATION,
        ORGANIZATION_GROUP,
        CLIENT_SCOPE,
        IDENTITY_PROVIDER,
        USER_FEDERATION_PROVIDER;

        @JsonValue
        public String code() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * The body of the apply's {@code 409} answer when an item names a missing object.
     *
     * @param error always {@link #ERROR}
     * @param item the index of the item that names the object
     * @param kind the kind of the missing object
     * @param name the missing object's name or ID
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Refusal(String error, Integer item, Kind kind, String name) {

        public static final String ERROR = "missing_reference";

        public static Refusal of(Integer item, MissingReference missing) {
            return new Refusal(ERROR, item, missing.kind(), missing.name());
        }

        public MissingReference missing() {
            return new MissingReference(kind, name);
        }
    }
}
