# Keycloak follow-ups

Improvements to Keycloak that would let the SPI capture user changes from events alone, without reading state that Keycloak is about to remove or relying on a later snapshot.
They were found while verifying the [002 spec](spec.md) against Keycloak 26.6.4 and 26.8.2.
Each entry names the current behaviour, the workaround in switchyard, and the proposed improvement.
None of them blocks Milestone 2a; they are candidates for upstream issues.

## Admin events

- **KF-1** Removing a single user session (`RealmAdminResource.deleteSession`) emits a `USER_SESSION` `DELETE` admin event whose path and representation name only the session ID and the offline flag.
  - Workaround: read the user ID from the session's stored row before the commit (`R-SPI-21`, `A-20`); with online sessions kept only in memory, the removal names no user and is ordered by the session ID alone (`CA-4`).
  - Proposal: add the user ID to the event, for example as a detail or in the representation.
- **KF-2** Adding a member to an organization (`POST organizations/{id}/members`) emits an `ORGANIZATION_MEMBERSHIP` admin event that names the user only by username and email; the user ID is in the request body.
  - Workaround: the model event `OrganizationMemberJoinEvent` (`R-SPI-17`).
  - Proposal: include the user ID in the resource path or as a detail, as for removals.
- **KF-3** Removing a managed member from its organization deletes the user without a user `DELETE` admin event.
  - Workaround: the model event `UserPreRemovedEvent` (`R-SPI-19`); `UserRemovedEvent` does not fire here, because the removal bypasses `UserManager`.
  - Proposal: emit a user `DELETE` admin event, or a detail on the membership event that the user was removed, and remove the user through `UserManager`.
- **KF-4** Changing a credential's user label (`setCredentialUserLabel`), moving a credential (`moveCredentialPositionUp`, `moveCredentialToFirst`) and disabling a credential type (`disableCredentialType`) emit no admin event.
  - Workaround: none; the next captured change or a resync heals it (`L-8`).
  - Proposal: emit a user `UPDATE` or `ACTION` admin event for each.
- **KF-5** Signing a user out (`UserResource.logout`) removes the online sessions with `backchannelLogout` and emits one `ACTION` admin event, with no event per removed session.
  - Workaround: one `USER_LOGOUT` item for the user (`R-SPI-20`, `A-13`, `L-5`).
  - Proposal: name the removed session IDs in the event, so the target can remove exactly those.

## User events

- **KF-6** `REVOKE_GRANT` is emitted both for revoking a consent (account console, `UserConsentManager`) and for revoking a token (`TokenRevocationEndpoint`), with different effects.
  - Workaround: tell them apart by the refresh token ID detail (`R-SPI-26`).
  - Proposal: a separate event type for token revocation, or a detail that names the kind.
- **KF-7** Revoking a consent also removes the client's client sessions from the user's online sessions (`backchannelLogoutUserFromClient`), but only when a consent existed, and the event does not say whether it did.
  - Workaround: check at the end of the transaction whether an online client session of that client is left, and send the `online` flag (`R-SPI-22`, `R-APL-14`).
  - Proposal: a detail on the event that online client sessions were removed.

## Model events

- **KF-8** Keycloak publishes model events for group, role, identity provider link and organization membership changes and for user removal, but none for user creation, profile and attribute changes, required actions, credentials and consents.
  - Workaround: admin events and user events (`R-SPI-17`, `R-SPI-18`), which miss changes made by extensions and by user federation syncs (out of scope until Milestone 2b).
  - Proposal: model events for these changes, so a listener sees every change to a user regardless of the path that made it.
- **KF-9** No model event is published when a user session is removed.
  - Workaround: admin events and the logout user event, plus `KF-1`.
  - Proposal: a session-removed model event with the session ID, the user ID and the offline flag.
