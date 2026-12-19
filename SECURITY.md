# Security policy

## Reporting a vulnerability

[Report a vulnerability](https://github.com/ahus1/switchyard-for-keycloak/security/advisories/new) privately through GitHub's security advisories, and don't open a public issue.
Only the maintainers see the report.
Report a vulnerability in Keycloak itself to the [Keycloak security team](https://www.keycloak.org/security), not here.

## Supported releases

For now, security fixes go into the latest Switchyard release only; a fix comes as a new release, not as a patch to an older one.
To get a fix, [upgrade Switchyard](docs/operations.md#upgrade-switchyard) to the latest release.
Each release lists the Keycloak versions it supports, see [Supported versions](docs/operations.md#supported-versions).

## What to read first

- The [threat model](docs/threat-model.md) lists the threats Switchyard adds to a Keycloak deployment, their mitigations, and the residual risks.
- The [security baseline](docs/development/security-baseline.md) describes the repository's security controls, where to review their results and their limits.
- [What users and operators may notice](docs/operations.md#what-users-and-operators-may-notice) lists what Switchyard doesn't do yet, including the limitations that affect Keycloak's security guarantees during a migration window; the [known limitations](.spec/known-limitations.md) hold their details.
- The [operations guide](docs/operations.md) lists the preconditions a deployment must keep, such as keeping the proxy's management port and the Keycloak instances on the internal network.
