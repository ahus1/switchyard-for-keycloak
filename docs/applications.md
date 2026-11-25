# Upgrades with Switchyard for application owners

This page is for owners of applications that log in through Keycloak, whose operator upgrades Keycloak with Switchyard.
In short: your users stay logged in, tokens stay valid, and your application needs no change; some requests take a bit longer, and you should not change your client in Keycloak until the operator says the upgrade is over.

## What happens during an upgrade

Your operator runs two Keycloak clusters side by side for a while, `BLUE` on the current version and `GREEN` on the new one, with Switchyard's proxy in front of both.
The proxy sends all traffic to one of them and copies every change to users and sessions to the other, so the operator can switch to the new version and back without logging anyone out.
This period is the migration window: it starts when the operator copies `BLUE`'s database and ends when the operator no longer needs the way back.
How long it takes depends on your organization.
A copy is quick when the operator promotes a read replica or restores a storage snapshot, and slower when it dumps and restores the database.
The window can last only as long as your organization can go without changing clients or realm settings.
Ask your operator for the dates.

Both clusters use the same public hostname, the same signing keys and the same realm configuration, so a token, a session or a cookie from one cluster works on the other.

## What your application and its users may notice

- **Added latency.**
  While Switchyard records, a request that changes a user or a session, such as a login, a token refresh or a logout, waits after Keycloak has saved the change until Switchyard has passed it on.
  This adds up to about twice the [dispatch timeout](reference.md#options-of-the-extension), which is `300ms` by default, so up to about `600ms`; it is usually much less.
  Requests that only read, such as a token introspection or the user info endpoint, add only the proxy's own hop.
- **The switch.**
  For a few minutes around each switch, the proxy drains: new requests go to the new cluster, while logins that started on the old one finish there.
  A request that depends on a change still on its way to the new cluster waits for it, up to the [hold timeout](reference.md#options-of-the-proxy), `2s` by default, on top of the latency above.
  A login page left open in a browser past the switch starts again, and the user logs in once more.
- **Email links.**
  A link from an email that belongs to a login in progress, such as a password reset, an email verification or a required action, may start a new flow when it is opened during a switch, for example in another browser; the user then logs in again. <!-- L-16 -->
  An identity provider account link confirmed by email then fails, and the user starts the login with the identity provider again.
- **Device and CIBA polls.**
  During a switch, the proxy holds a poll of the device authorization flow or of CIBA until the approval has reached the new cluster, up to the hold timeout; a CIBA poll may also wait for other logins of the same realm.
  Only when the hold times out during a long backlog can the poll reach the new cluster before the approval: it then gets `authorization_pending`, and the next poll succeeds.
  If it comes before the device authorization or the CIBA request itself has arrived there, it gets `invalid_grant`, which ends the flow, and the user starts it again.
- **Consoles.**
  After a switch between Keycloak versions, an open Admin Console or Account Console can show an error; reloading the page fixes it, and the user stays logged in. <!-- L-30 -->
  Your application is not affected.
- **User-managed access.**
  If your application uses user-managed access (UMA), the proxy refuses changes to the resources that users own, the permissions they share, the permission requests they receive and their user-managed policies during the window, with `409` and `temporarily_unavailable` from the protection API, because Switchyard does not copy them. <!-- L-26 -->
  A user who revokes a share during the window gets an error, and the requesting party keeps access until the window ends, unless the operator makes the revoke on both clusters.
  A permission request at the token endpoint during the window is not refused, but it may be missing after a switch; this grants no access, and the requesting party asks again.
- **Organization invitations.**
  Switchyard does not copy organization invitations, so the proxy refuses sending or removing them during the window; accepting an invitation keeps working. <!-- R-PRX-55 -->
- **Security event tokens.**
  If your application receives Shared Signals Framework (SSF) events from Keycloak by polling, it misses the events still pending on the other cluster after a switch, and the events of a cluster that the operator stops before they were delivered. <!-- L-36 -->
  Events that Keycloak pushes to your application are lost only if the operator stops a cluster before it delivered them.

## Flows that keep working

Across a switch, and in both directions, these keep working without action from your users:

- logins with OpenID Connect and SAML, including logins through an identity provider, and single sign-on into other applications;
- token refreshes, also with refresh token rotation, token introspection, token revocation and the user info endpoint;
- offline tokens;
- service accounts, the client credentials grant, and their refresh tokens;
- the device authorization flow and CIBA, pushed authorization requests and SAML artifact resolution;
- logouts.

The operator's [list of what Switchyard replicates](operations.md#what-switchyard-replicates) has the details.

### What to test

Before the upgrade in production, test your application's own flows across a switch in a staging environment that runs Switchyard, or in the [Compose example](../examples/compose/README.md), which runs Keycloak, Switchyard and the proxy on one machine.
Log in, switch to the other cluster, and check that a refresh, a call to your API and a logout still work; then switch back.
Test SAML logout and any flow that your application builds on its own Keycloak extensions especially, because Switchyard's tests do not cover them.

## Logout

- **Back-channel logout.**
  Your application receives a back-channel logout once, from the cluster where the logout happens. <!-- D-23 -->
  The other cluster removes the session without sending it again, so your application never receives it twice.
  It may receive none if the logout happens on a cluster that does not yet know your application's part of the session, for example in the moment of a switch, while the change is still on its way; during a switch, the proxy holds the logout until the change has arrived, for up to the hold timeout.
- **Front-channel logout and SAML logout.**
  These run in the user's browser on the cluster that serves it, as without Switchyard.
  During a switch, the proxy sends each step of a SAML logout through the browser to the cluster where it started. <!-- L-34 -->
  A logout that is still open when the switch ends continues on the new cluster if the operator keeps sessions in Keycloak's database; otherwise it fails at the next application, the user stays signed in to Keycloak, and the applications that the logout did not reach yet keep their sessions until the user signs out again.
  If your application uses SAML logout, include it in your test.

## Offline tokens and SAML sessions

Offline sessions and SAML sessions move with the user between the clusters like any other session.
Their timers continue across a switch: the session keeps its start time, the later of the two last refreshes counts, and the realm's timeouts are the same on both clusters, so the idle and maximum lifetimes neither restart nor shorten.
An offline token issued on one cluster refreshes on the other.

## Events and webhooks

An event listener or webhook in Keycloak sees each event once, on the cluster where the event happens.
It does not see the same change again when Switchyard copies it to the other cluster, so audit trails and provisioning hooks need no deduplication.

## The freeze

During the migration window, Switchyard copies users and their sessions, not the configuration of the realm, so the configuration stays frozen.
Until the operator says the window is over, don't:

- rotate client secrets or keys;
- add redirect URIs, clients or client scopes, or change existing ones;
- register clients with dynamic client registration;
- write to the admin REST API other than to users, their group and role memberships and their sessions.

While Switchyard records, the proxy refuses such a change with `409` and a message that the change is paused, with `{"errorMessage":"…"}` from the admin REST API and `{"error":"temporarily_unavailable",…}` from dynamic client registration; the same request succeeds after the window.
Plan such changes before or after the window.

## Reach Keycloak only through the proxy

During the window, your application and its users reach Keycloak only through the public hostname, which points at the proxy, also for back-channel calls such as token, introspection, user info and logout requests.
A call that goes to a Keycloak node directly misses the proxy's routing: it may reach the cluster that does not serve, see an outdated state there, or reach a cluster before a change that it depends on.
