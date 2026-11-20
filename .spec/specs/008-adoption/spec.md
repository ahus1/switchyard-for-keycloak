# 008 Adoption

Status: draft, a conversation starter; not reviewed.

## Goal

An administrator who has never seen Switchyard can judge from the user-facing docs whether it fits their deployment, and run a real upgrade without reading the code or the tests.
The findings come from a walkthrough of the docs and the sandbox as a new administrator, after Milestone 2e.

## Scope

In scope: the user-facing docs (`README.md`, `docs/operations.md`, `docs/sandbox.md`) and small helper script changes.

Out of scope:

- Release artifacts, CI and the test matrix of supported versions ([007](../007-release/spec.md)).
- Changes to the extension's or the proxy's behaviour.

## Findings

Major friction:

- **Keycloak options:** the operations guide lists the extension's options but has no complete example of a node's start options; `--health-enabled=true`, which the proxy's readiness check needs, is never named, and `--proxy-headers forwarded` reads as a description rather than an instruction.
- **Kubernetes and the Keycloak Operator:** the guide does not say how to add the extension and its options to a Keycloak custom resource, how to run `GREEN` as a second resource on the cloned database, or how to keep `GREEN` out of `BLUE`'s cluster with DNS-based discovery.
- **TLS on the proxy's public port:** the deployment diagram shows HTTPS reaching the proxy, but the guide names no option for it; TLS between the components is untested.
- **Backing out:** the PRFAQ promises that the load balancer can bypass the proxy in an emergency, but the guide has no section on bypassing the proxy during a migration window or on removing Switchyard afterwards.
- **Cloning the database:** the cutover says to clone `BLUE`'s database, but not how, for example with `pg_dump` and `pg_restore` or a storage snapshot, and how the clone's duration affects the queue size.

Minor friction:

- The sandbox guide lists neither all the images it pulls (it also pulls Jaeger and an LDAP image, and builds two Keycloak images) nor a rough first-run time.
- The LDAP walkthrough needs `ldapsearch` and an authenticator app, which the prerequisites do not list.
- Specification IDs, such as `C-14` and `L-*`, appear in the user docs without an explanation.
- `dev/status.sh` prints one long line of JSON.
- `dev/capture.sh` is not documented.
- A killed sandbox process leaves `dev/.generated/sandbox.env` behind, which the sandbox guide does not mention.

## Open questions

- Which of the major items need a test, for example TLS on the public port, and which are documentation only?
- Does the Operator guidance become a tested recipe, or a documented but untested one?
- Do the specification IDs stay in the user docs, with a link that explains them, or go?
