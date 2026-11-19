// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

/**
 * One item of a batch (R-WIRE-2).
 * <p>
 * A field that is null is not managed by the item, and the target leaves that state untouched (C-6).
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonSubTypes({
        @JsonSubTypes.Type(value = UserUpsert.class, name = UserUpsert.TYPE),
        @JsonSubTypes.Type(value = FederatedUserUpsert.class, name = FederatedUserUpsert.TYPE),
        @JsonSubTypes.Type(value = SessionSync.class, name = SessionSync.TYPE),
        @JsonSubTypes.Type(value = SessionLogout.class, name = SessionLogout.TYPE),
        @JsonSubTypes.Type(value = UserDelete.class, name = UserDelete.TYPE),
        @JsonSubTypes.Type(value = UserLogout.class, name = UserLogout.TYPE),
        @JsonSubTypes.Type(value = UserSessions.class, name = UserSessions.TYPE),
        @JsonSubTypes.Type(value = GrantRevoke.class, name = GrantRevoke.TYPE),
        @JsonSubTypes.Type(value = SingleUsePut.class, name = SingleUsePut.TYPE),
        @JsonSubTypes.Type(value = SingleUseRemove.class, name = SingleUseRemove.TYPE),
        @JsonSubTypes.Type(value = TokenRevoke.class, name = TokenRevoke.TYPE),
        @JsonSubTypes.Type(value = StoredEvent.class, name = StoredEvent.TYPE),
        @JsonSubTypes.Type(value = StoredAdminEvent.class, name = StoredAdminEvent.TYPE)
})
public sealed interface SwitchyardPayload permits UserUpsert, FederatedUserUpsert, SessionSync, SessionLogout, UserDelete, UserLogout, UserSessions, GrantRevoke,
        SingleUsePut, SingleUseRemove, TokenRevoke, StoredEvent, StoredAdminEvent {

    /** The user the item names, or {@code null} for an item that names none, such as a single-use record. */
    String userId();
}
