# Security policy

## Reporting a vulnerability

Report a vulnerability in keycloak-switchyard privately, through GitHub's private vulnerability reporting ("Report a vulnerability" on the repository's Security tab).
Please don't open a public issue for it.

Report a vulnerability in Keycloak itself as [Keycloak's security policy](https://github.com/keycloak/keycloak/security/policy) describes.

## What to read first

- The [threat model](docs/threat-model.md) lists the threats keycloak-switchyard adds to a Keycloak deployment, their mitigations, and the residual risks.
- The [known limitations](.spec/known-limitations.md) list what keycloak-switchyard doesn't do yet, including the limitations that affect Keycloak's security guarantees during a migration window.
- The [operations guide](docs/operations.md) lists the preconditions a deployment must keep, such as keeping the proxy's management port and the Keycloak instances on the internal network.
