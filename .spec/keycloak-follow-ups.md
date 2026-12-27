# Keycloak follow-ups

Improvements to Keycloak that would let the SPI capture changes without reading state that Keycloak is about to remove, relying on a later snapshot, or wrapping Keycloak's classes.
Some entries describe behaviour that looks accidental rather than designed; a later Keycloak version may change it, so the SPI and the operations guide name them explicitly.
This is the current list across all milestones; entries keep their IDs, and an entry that Switchyard no longer needs moves to its own section with one line; the git history keeps its details.
`KF-1` … `KF-12` were found while verifying the [002 spec](specs/002-single-upgrade/spec.md) against Keycloak 26.6.4 and 26.8.2, `KF-13` while reviewing the [003 spec](specs/003-multi-node/spec.md), `KF-14` while implementing the [005 spec](specs/005-completeness/spec.md), `KF-15` and `KF-16` while implementing the [006 spec](specs/006-federated-users/spec.md), `KF-17` while implementing the [009 spec](specs/009-hardening/spec.md), `KF-18` while planning the [026 spec](specs/026-durable-replication/spec.md), and `KF-19` and `KF-20` while implementing the [031 spec](specs/031-recoverable-recording-and-replication/spec.md).
Each entry names the current behaviour, the workaround in Switchyard, the proposed improvement, and its status: open, filed upstream with the issue link, or resolved with the Keycloak version.
None of them blocks a milestone; they are candidates for upstream issues.
The limitations they would remove are in the [known limitations](known-limitations.md).

## Model events

- **KF-8** Keycloak publishes model events for group, role, identity provider link and organization membership changes and for user removal, but none for user creation, profile and attribute changes, required actions, credentials and consents.
  - Workaround: the wrapped user provider, its user models and the wrapped federated storage capture every write through them (`D-98`, `D-100`); a precondition rules out writes that bypass them (`D-214`), and a user changed another way is resynced (`R-RSY-1`).
  - Proposal: model events for these changes, so a listener sees every change to a user regardless of the path that made it.
  - Status: open, not filed upstream.

## Providers

- **KF-14** `JpaEventStoreProviderFactory.invalidate` casts `session.getProvider(EventStoreProvider.class)` to `JpaEventStoreProvider` to clear expired admin events (`ClearExpiredAdminEvents`, in 26.6.4 and 26.8.2), so a store that wraps the JPA store makes that scheduled task fail with a `ClassCastException`.
  - Workaround: the wrapped event store is a subclass of `JpaEventStoreProvider` when the delegate is the JPA store (`D-92`).
  - Proposal: let the factory clear expired admin events through its own provider, for example `session.getProvider(EventStoreProvider.class, "jpa")`, or through a method of `EventStoreProvider`.
  - Status: open, not filed upstream; the Keycloak nightly built from commit `ae9c6a33bb01a4e0e7249f610c6d97111388458b` casts the store of its own provider ID instead (030), so the workaround stays while a supported version casts the default store.

- **KF-15** `UserCache.evict(realm, user)` clears the user's entry by ID, username and email, but not the separate cache entries of the user's consents and verifiable credentials (`<userId>.verifiableCredentials`), and there is no eviction by user ID alone (26.8.2).
  - Workaround: the apply evicts with a detached user model (`D-114`) and invalidates the verifiable credentials with a removal that finds nothing (`D-113`); it writes consents and identity provider links through `session.users()`, whose cache layer invalidates their entries.
  - Proposal: an eviction by realm and user ID in `UserCache` that also clears the user's consents and verifiable credentials.
  - Status: open, not filed upstream.

- **KF-16** Keycloak code reaches the implementation behind a provider, a factory or a model by casting it to a class or an interface, for example `JpaEventStoreProviderFactory.invalidate` to `JpaEventStoreProvider` (`KF-14`), `UserCredentialManager.getStoreForUser` to `UserCredentialStore`, and `UserSessionPersistentChangelogBasedTransaction` the default `UserSessionProvider` to `PersistentUserSessionProvider` when it imports a session (26.6.4 and 26.8.2), so every wrapper must subclass the class or implement every interface of the delegate.
  - Workaround: the wrapped event store subclasses `JpaEventStoreProvider` (`D-92`), the wrapped federated storage is a dynamic proxy over all the delegate's interfaces (`D-111`), and the user model proxies rely on no code casting a user model to a class (`A-46`).
  - Proposal: an `unwrap(Class<T>)` method, as in JPA's `EntityManager.unwrap`, on providers, factories and models, with a default that returns the object itself when it is an instance of the type; a wrapper overrides it to ask its delegate, and Keycloak calls it instead of casting.
    It also lets wrappers stack, so several extensions can wrap the same provider, and lets an extension reach a delegate's own methods, such as the JPA entity behind a model, without knowing how many wrappers sit in between.
    Providers and factories can come first and models later: a wrapped `UserSessionProvider` that returns Keycloak's own models, notes the state and notes of each session it hands out and compares them after the commit, would capture a session's state changes for every session store (`D-184`); it needs no `unwrap`, only keycloak/keycloak#55515, since in 26.6.4 and 26.8.2 loading a session that is not in the cache fails with a `ClassCastException` and logout-all and realm removal leave each node's cached sessions in place.
    Models follow for wrappers of the models themselves, such as the user session casts to `UserSessionAdapter` in `ClientSessionPersistentChangelogBasedTransaction` and `InfinispanUserSessionProvider` (26.8.2).
    Where Keycloak casts its own provider, a lookup by the factory's ID avoids the cast without `unwrap`.
  - Backports: Switchyard may require a minimum patch release (`D-208`), so a backport of these changes to the patch releases of the supported minors lets Switchyard use them without waiting for a new minor.
  - Related: `AbstractUserSessionClusterListener` checks the default `UserSessionProvider` and `UserLoginFailureProvider` with `instanceof`, so with a wrapper as the default it silently ignores realm logout-all, realm removal and the login failure cluster events (26.6.4 and 26.8.2); it should fetch the provider by the factory's ID.
  - Status: the places where Keycloak reaches its own implementation (the cluster listener, the changelog transaction by a direct reference, and the event store, the realm provider and the session expiration by ID) are filed as keycloak/keycloak#55515, with the draft pull request keycloak/keycloak#55516 for Keycloak 27.0 and no backport; the `unwrap` proposal for the remaining casts of providers and factories is filed as keycloak/keycloak#55519, with the draft pull request keycloak/keycloak#55520, and models are not filed yet.

- **KF-19** Keycloak 26.6, 26.7 and 26.8 before 26.8.3 change the database for a provider's Liquibase changelog before they refuse to start under the migration strategies `manual` and `validate` (26.6.4, 26.7.5 and 26.8.0).
  Reading the changelog creates its changelog table without the database lock, whatever the strategy, so nodes that first start together can collide; and 26.6 applies an outdated changelog under `manual` instead of exporting it, when Keycloak's own changelog is current.
  - Workaround: none in the extension; the operations guide says to start one node first and to start again after the refusal (`L-53`), and `SchemaIT` asserts each minor's behaviour.
  - Proposal: backport keycloak/keycloak#49061, which exports the changesets under `manual`, to 26.6, and keycloak/keycloak#54322, which reads the changelog table without creating it and reached 26.8.3 as keycloak/keycloak#54936, to 26.6 and 26.7.
  - Status: resolved in Keycloak 26.7 for `manual` and 26.8.3 for the changelog table; not backported.
- **KF-20** With the feature `persistent-user-sessions` disabled, Keycloak keeps online sessions only in its caches, which commit apart from the database transaction and publish no change of a session that an extension could record reliably: events miss note changes, client sessions added by single sign-on, and detached and bulk writes, and a cache listener sees a change after the transaction, when a crash can lose it (26.8.2).
  - Workaround: none yet; Switchyard does not replicate these sessions (`L-54`), and the operator enables the feature before waking Switchyard; the roadmap plans a wrapper of the session provider that writes its own outbox entry in the database transaction.
  - Proposal: a transactional outbox of the in-memory session store itself: each session change writes an entry in the request's database transaction, which an extension can drain, so a replica or a peer cluster sees every change once it commits and none that rolled back.
  - Status: open, not filed upstream; a change in Keycloak is unlikely, so Switchyard solves it itself.

## No longer needed

Since Milestone 2e, the wrapped user provider, its user models and the wrapped federated storage capture these changes (`D-100`).

- **KF-2** Adding an organization member emits an admin event without the user ID.
- **KF-3** Removing a managed member from its organization deletes the user without a user `DELETE` admin event.
- **KF-4** Changing a credential's label or position, and disabling a credential type, emit no admin event.
- **KF-13** Validating a HOTP code, a recovery code or a WebAuthn assertion updates the credential without an event.

Since 031, the extension keeps its obligations in an outbox table of its own on every supported version and no longer touches Keycloak's `OUTBOX_ENTRY` (`R-SPI-112`).

- **KF-18** Keycloak 26.7 and later offer their outbox table `OUTBOX_ENTRY` to extensions only through internal classes of the JPA model, `OutboxEntryEntity` and `OutboxStore`.

Since 031, the extension records a session from the rows that Keycloak writes for it, in the same transaction (`R-SPI-1`, `R-SML-3`), and events add no obligations (`D-369`).

- **KF-1** Removing a single user session emits an admin event that names only the session ID and the offline flag, not the user.
- **KF-5** Signing a user out emits one admin event for the user, with no event per removed session.
- **KF-6** `REVOKE_GRANT` is emitted both for revoking a consent and for revoking a token.
- **KF-7** Revoking a consent also removes the client's online client sessions, and the event does not say whether it did.
- **KF-9** No model event is published when a user session is removed.
- **KF-10** A login made only to get an offline token loses its online session in the code exchange, and the `CODE_TO_TOKEN` event does not say so.
- **KF-11** Ending a user's sessions of one application in the account console emits a `LOGOUT` event that names neither the session's form nor whether the session was removed.
- **KF-12** Refresh token reuse detection detaches the client session but reports it only with a `REFRESH_TOKEN` error event.
- **KF-17** No event is emitted when a user session's state changes, for example when a front-channel or brokered logout starts.
