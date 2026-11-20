# 009 Hardening

Status: draft, a conversation starter; not reviewed.

## Goal

An operator under pressure sees why a cluster falls behind and can act on it, and a security reviewer can approve Switchyard for production without conditions that only code changes can meet.
The findings come from the stakeholder walkthroughs after Milestone 2e, by an on-call SRE, a security reviewer and a Keycloak maintainer.

## Scope

In scope: changes to the extension's and the proxy's behaviour, with their tests and docs.

Out of scope:

- Documentation that needs no code change ([008](../008-adoption/spec.md)).
- CI, release signing and the supply chain ([007](../007-release/spec.md)).
- Metrics, which stay in Milestone 2g.

## Draft requirements

To be turned into EARS requirements once the open questions are settled.

- WHEN a delivery to a cluster fails with a status other than `204` or `422`, or times out, THE proxy SHALL log a `WARN` with the cluster, the status and the sequence ID, at most once per cluster and status for a given time, instead of only at `DEBUG`.
- WHEN a request to the proxy's management interface or to the extension's endpoint fails authentication, THE receiver SHALL log a `WARN` with the caller's address, rate-limited.
- WHEN a cutover, sleep, wake, capture or purge succeeds or is refused, THE proxy SHALL log the caller's address with the old and the new state, so an audit can tell who acted.
- WHEN the proxy or the extension starts with a shared secret shorter than an agreed minimum, THE component SHALL refuse to start.
- WHEN the extension's proxy URL or the proxy's cluster URLs use `http` rather than `https`, THE component SHALL log a `WARN` at startup.
- THE end-to-end tests SHALL cover TLS between the extension, the proxy and the clusters, and on the proxy's public port.
- WHEN an operator forces a rollback while the target's queue is not empty, THE proxy SHALL switch traffic, keep the queue, and report what was not yet applied, so the operator can resync it.

## Open questions

- A forced rollback breaks the guarantee that the target holds all changes before it gets traffic: is it worth it, or is bypassing the proxy at the load balancer, as documented in 008, the emergency path?
- How does an operator find the users to resync after a rejected batch, when the proxy cannot read the encrypted items (`D-97`) and the source logged nothing: does the source extension log the user IDs of each batch, and at which level, given that they are personal data?
- What is the minimum length of the shared secret, and does the check count bytes of a Base64 value like the encryption key?
- Does the extension refuse to capture, or only warn, on a Keycloak version that no test covers?
- Does the status page get an option to require the secret, or to turn it off?
- Does a node that dies between its commit and its dispatch need a mitigation, or only a known limitation?
