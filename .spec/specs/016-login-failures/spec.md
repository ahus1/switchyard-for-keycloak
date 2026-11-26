# 016 Login failures

Status: draft, a collection of ideas; not reviewed.

## Goal

Brute-force detection holds across a switch and a rollback: a user locked out on one cluster stays locked out on the other, and an administrator who unlocks a user unlocks the user on both, where Keycloak persists login failures (`L-38`).
This is part of Milestone 2 (`D-209`, `D-235`), split from [013](../013-completeness/spec.md).

Personas: the security reviewer, who checks that a switch gives an attacker no new count, and the on-call SRE, who unlocks a user during an upgrade.

## Scope

In scope: capturing and applying login failures on Keycloak 26.8 and later with persistent login failures, applying them on 26.6 and 26.7, and the preflight check's warning for the in-memory login failures.

Out of scope:

- Capturing the in-memory login failures, unless a patch release fixes `KF-16` (`D-208`).

## Ideas

- WHILE Switchyard records on a node of Keycloak 26.8 or later with persistent login failures (`LOGIN_FAILURES_V2`, the default), WHEN a transaction adds, changes, clears or removes a user's login failure, or removes all of a realm's, THE extension SHALL send it in the transaction's batch, and THE other cluster SHALL merge it into its own record, as below.
  Why: an administrator who unlocks a user on one cluster unlocks the user on both, and a temporary lockout holds after a switch, so a switch no longer gives an attacker a new count (`L-38`).
  The extension SHALL wrap the login failure provider only when its delegate is `jpa`, as it does for the event store (`D-92`); Keycloak 26.8 reaches that provider only through its interface, so this needs no change in Keycloak, unlike the in-memory provider (`KF-16`).
  A Hibernate listener, as for the session rows (`D-184`), would see neither which clear ran nor all changes: `JpaUserLoginFailureProvider` creates a record with the named query `insertLoginFailure` and removes all of a realm's with `deleteLoginFailureByRealm`, and Hibernate fires no entity events for such statements (Keycloak 26.8.2).
- THE item SHALL carry the record's state after the commit, and whether the transaction cleared the failures, the primary ones (`clearFailures`) or also the secondary ones (`clearPrimaryAndSecondaryAuthFailures`), so the target can merge instead of overwrite, in the style of a CRDT (user input):
  - a removal of the record, or of all of a realm's records, removes them on the target;
  - a clear clears the target's record first, and the state after it is then merged, as `DefaultBruteForceProtector.failure` can clear and count again in one transaction;
  - the counters (`numFailures`, `numTemporaryLockouts`, `numSecondaryAuthFailures`) merge as the larger value, by incrementing the target's up to the item's, as the model has no setter for them;
  - `lastFailure` and `failedLoginNotBefore` merge as the larger value, and `lastIPFailure` goes with the larger `lastFailure`.

  Why: failures that both clusters count while draining then add up to at least the larger count, and a temporary lockout set on either cluster holds on both, in any order of delivery, so the merge needs no race guard.
  Replicating the state instead would cost about as much in the apply, as the counters have no setter there either, but loses the counts of one cluster while draining unless a race guard with a version per record rejects stale writes, so the merge is simpler overall (user input).
  The merge does not try harder (user input): a clear also removes the failures that the target counted and the source did not see, which only lets a user start a new count a little early, and the merge does not run the brute force protector's decisions again, so a merged count that reaches a lockout locks the user only at the next failure; a permanent lockout disables the user, which is replicated already.
- THE extension SHALL send every change of a login failure as a regular batch, without coalescing a user's failures (user input).
  Guessing passwords for a user fills the queue only until the user is locked: while a user is locked, the username and password form, the OTP and recovery code forms and the direct grant's `ValidateUsername` answer with `forceChallenge`, and the browser's X.509 authenticator with `attempted`, so they record no failure, and the CIBA, device and token exchange grants refuse without calling the brute force protector (Keycloak 26.8.2).
  Only the direct grant's X.509 authenticator answers a locked user with `failure` (`ValidateX509CertificateUsername`), which records a failure for each request, but it needs a client certificate that Keycloak trusts and maps to the user.
  A guess for a user that does not exist records nothing (`AuthenticationManager.lookupUserForBruteForceLog`), and failures that the `bruteforce` executor still processes when the lockout starts add at most a few more batches.
  So the batches per user are bounded by the realm's settings: the failures up to the failure factor, then one burst per lockout, and a quick login failure locks the user for the minimum quick login wait.
- This spec widens the scope of the [002 spec](../002-single-upgrade/spec.md#scope), which keeps failure counters and temporary lockouts per cluster to keep the start simple; as Switchyard matures, it replicates them where Keycloak persists them (user input).
  Its plan SHALL record that change as a decision, and narrow `L-38` to Keycloak 26.6 and 26.7 and to the in-memory login failures.
- WHEN the preflight check runs and a node of Keycloak 26.8 or later runs the deprecated in-memory login failures (`LOGIN_FAILURES_V1`), THE preflight check SHALL warn, naming the cluster and the node, that Switchyard does not replicate its login failures (`L-38`), and the next step SHALL suggest enabling `login-failures:v2`, the default; THE extension SHALL then capture none on that node, as on 26.6 and 26.7.
- On Keycloak 26.6 and 26.7, which keep login failures only in memory, the extension SHALL capture none and log this once at startup, and SHALL still apply the login failures that a cluster of 26.8 or later sends, through Keycloak's provider API, so a rollback from 26.8 keeps them; `L-38` stays for changes made on these versions, unless a patch release of them backports the fix of `KF-16` for the in-memory login failures, which Switchyard may then require (`D-208`).

## Open questions

None.
