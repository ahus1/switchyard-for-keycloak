# 036 Maven dependency updates

Status: accepted; frozen.

## Goal

Dependabot proposes updates to the Maven dependencies and plugins used to build, test and ship Switchyard for Keycloak in pull requests against `main`.
The maintainer reviews those proposals so dependencies stay current and compatible.
For any maintained non-default branch, the maintainer selects updates to backport from `main`.
The build tracks the latest patch releases of the current Quarkus major and minor line for security and currency, and the maintainer keeps the Keycloak 26.8 test target current.
Security is part of keeping dependencies current: the goal is no known CVEs in the build's dependencies.
Dependabot's coverage is limited, so the absence of a pull request does not prove that the build has no vulnerabilities.

Personas: the [security reviewer](../../personas.md#security-reviewer) needs an inspectable supply chain; the [new contributor](../../personas.md#new-contributor) needs dependency changes to keep the build and supported upgrades working.

## Scope

In scope:

- Dependabot update pull requests against `main` for Maven dependencies and plugins it supports, including security updates.
- Weekday checks for Maven version updates and Dependabot's security update mechanism.
- Updating Quarkus to its latest patch release, and Maven build dependencies to the latest versions supported by Quarkus, where Dependabot can propose them.
- Identifying gaps in Dependabot's coverage and handling updates it cannot propose manually.
- Preserving the supported Keycloak upgrade paths, the SPI's compile baseline and the Quarkus and Java constraints of `C-2`.

Out of scope:

- An assertion that a build is free of unknown, unreported or undetected vulnerabilities.
- Automatically merging dependency updates or changing the supported Keycloak minor versions without a maintainer's decision.
- Updating an operator's Keycloak installation or its dependencies; the SPI uses libraries supplied by that installation.
- Scanning container OS packages or changing their automatic respin, which [035](../035-automatic-security-respin/spec.md) covers.
- A new support policy or automatic rebuild of already published releases.
- A formal exception approval process or a promised review period for findings without a compatible fix.
- A separate vulnerability scanner, comprehensive Maven dependency coverage or a vulnerability-free guarantee.
- Automated updates for non-default branches; maintainers select updates to backport when needed.
- General update automation for npm, container images and other non-Maven ecosystems; the existing checks for GitHub Actions and pinned tools remain in place.

## Requirements

### [CI and release](../../capabilities/ci-and-release.md)

#### Dependency updates

- **R-CI-28** THE repository SHALL configure Dependabot to propose available Maven dependency and plugin updates it supports in pull requests against `main`, including security updates for eligible alerts, without merging them automatically.
- **R-CI-29** WHEN a proposed update changes Keycloak, Quarkus or a dependency whose version must match either platform, THE maintainer SHALL check compatibility and preserve the constraints of `C-2` before merging it.
- **R-CI-31** THE repository SHALL keep the oldest supported Keycloak version as the SPI compile baseline and SHALL NOT let Dependabot propose changing it; the maintainer updates the Keycloak 26.8 test target manually, while retaining the oldest supported 26.8 patch as the source of the patch upgrade path.
  Why: Dependabot cannot see the test target's version, and the baseline changes only with the supported versions.
- **R-CI-32** WHEN Dependabot can propose a new Quarkus patch release in the major and minor line required by `C-2`, THE repository SHALL let it propose updating Quarkus to that release without changing the major or minor version.
- **R-CI-33** WHEN Dependabot proposes Maven build dependency updates, THE maintainer SHALL choose versions supported by the selected Quarkus release without overriding platform compatibility constraints.
- **R-CI-34** WHEN an update fixes a known security vulnerability, THE update proposal SHALL bypass any cooldown applied to other updates.
- **R-CI-27** THE repository SHALL configure Dependabot to check for Maven version updates every weekday.
  Dependabot's security updates follow its advisory-driven mechanism rather than a separate scheduled scanner.

#### Vulnerability findings

- **R-CI-35** WHEN Dependabot reports a finding or cannot complete an update, THE result SHALL NOT block pull requests, releases or snapshots.
  Why: dependency updates are housekeeping rather than a quality gate.

#### Contributor guidance

- **R-CI-30** THE contributor guidance SHALL explain where to find Dependabot update results and how to handle dependencies it cannot update.

## Restated and withdrawn from earlier specs

- **R-CI-18** (restated) THE repository SHALL let Dependabot propose updates of the pinned actions once a week, so the SHA pins of `R-CI-16` do not age without notice, with the existing seven-day cooldown except for security updates as required by `R-CI-34`.
  Maven dependencies no longer stay exclusively manual: their update proposals and compatibility review follow `R-CI-28` and `R-CI-29`.

## Assumptions

- **A-94** Dependabot and its advisory data have incomplete coverage and may report false positives or miss vulnerabilities; an absence of alerts or pull requests is not a clean bill of health.
- **A-95** A fix may be unavailable or incompatible with a supported Keycloak or Quarkus version, so zero known findings may not be immediately achievable without changing the supported platforms.

## Ideas for the plan

- Check Dependabot's coverage of the reactor, property-managed versions, imported BOMs and plugins, and document gaps rather than adding a second tool.
- Check that a Keycloak patch update keeps the test matrix and version declarations in step, and that Quarkus-managed dependencies remain compatible; handle unsupported updates manually.
- Use Dependabot's [`daily` interval](https://docs.github.com/en/code-security/reference/supply-chain-security/dependabot-options-reference#schedule-), which runs on weekdays only, instead of a cron schedule.
- For a maintained non-default branch, backport selected updates from `main`.
  Dependabot's [`target-branch`](https://docs.github.com/en/code-security/reference/supply-chain-security/dependabot-options-reference#target-branch-) changes the target of version updates, while security update pull requests target only the default branch.

## Open questions

None.
