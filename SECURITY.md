# Security policy

## Reporting a vulnerability

keycloak-switchyard follows [Keycloak's security policy](https://www.keycloak.org/security), for vulnerabilities in keycloak-switchyard as well as in Keycloak itself.
Report them privately as the policy describes, and don't open a public issue.

## What to read first

- The [threat model](docs/threat-model.md) lists the threats keycloak-switchyard adds to a Keycloak deployment, their mitigations, and the residual risks.
- The [known limitations](.spec/known-limitations.md) list what keycloak-switchyard doesn't do yet, including the limitations that affect Keycloak's security guarantees during a migration window.
- The [operations guide](docs/operations.md) lists the preconditions a deployment must keep, such as keeping the proxy's management port and the Keycloak instances on the internal network.
