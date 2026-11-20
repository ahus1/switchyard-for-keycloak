// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.Arrays;
import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * One item of a batch on the wire: its type and clear fields, and its payload encrypted in {@code body} (R-WIRE-2, R-WIRE-16, D-106).
 * The proxy reads only the type and the clear fields, and passes {@code nonce} and {@code body} on unchanged (R-PRX-41).
 * Both are bytes in memory and base64 in JSON, so a queued item holds no base64 text (D-123).
 *
 * @param nonce the 96-bit nonce
 * @param body  the AES-256-GCM ciphertext of the {@link SwitchyardPayload} without the fields that its clear fields repeat (D-123)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SwitchyardItem(String type, ClearFields clear, byte[] nonce, byte[] body) {

    /** An item with the type and clear fields of the payload and the given encrypted body. */
    public static SwitchyardItem of(SwitchyardPayload payload, byte[] nonce, byte[] body) {
        return new SwitchyardItem(typeOf(payload), ClearFields.of(payload), nonce, body);
    }

    public String userId() {
        return clear == null ? null : clear.userId();
    }

    public static String typeOf(SwitchyardPayload payload) {
        return switch (payload) {
            case UserUpsert u -> UserUpsert.TYPE;
            case FederatedUserUpsert u -> FederatedUserUpsert.TYPE;
            case SessionSync s -> SessionSync.TYPE;
            case SessionLogout l -> SessionLogout.TYPE;
            case UserDelete d -> UserDelete.TYPE;
            case UserLogout l -> UserLogout.TYPE;
            case UserSessions s -> UserSessions.TYPE;
            case GrantRevoke g -> GrantRevoke.TYPE;
            case SingleUsePut p -> SingleUsePut.TYPE;
            case SingleUseRemove r -> SingleUseRemove.TYPE;
            case TokenRevoke t -> TokenRevoke.TYPE;
            case StoredEvent e -> StoredEvent.TYPE;
            case StoredAdminEvent e -> StoredAdminEvent.TYPE;
        };
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof SwitchyardItem item && Objects.equals(type, item.type) && Objects.equals(clear, item.clear)
                && Arrays.equals(nonce, item.nonce) && Arrays.equals(body, item.body);
    }

    @Override
    public int hashCode() {
        return Objects.hash(type, clear, Arrays.hashCode(nonce), Arrays.hashCode(body));
    }

    @Override
    public String toString() {
        return "SwitchyardItem[type=" + type + ", clear=" + clear + "]";
    }
}
