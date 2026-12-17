# 036 Maven dependency updates: technical plan

Status: accepted; frozen.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md).
The decisions are recorded in [decisions.md](../../decisions.md).

## Versions

No application dependency, module boundary or Java release changes.
The feature adds a `maven` entry to `.github/dependabot.yml`, a page for contributors and a release-notes line, and changes nothing that ships.
Dependabot reads `pom.xml` and the module POMs; the versions that it may propose are those of the properties in the root POM:

- `quarkus.platform.version`, which the proxy's `quarkus-bom` import and the root POM's `quarkus-maven-plugin` read directly;
- `keycloak.baseline.version`, which `switchyard-spi` and `switchyard-e2e-providers` read directly and which is the SPI's compile baseline (`C-2`);
- `keycloak.latest.version`, which no dependency reads directly: `keycloak.green.version` and `keycloak.green.providers.version` pass it on to the artifacts that `switchyard-e2e` copies;
- `micrometer.version`, `vertx.version`, `jackson.version` and the test libraries, which the Quarkus platform aligns or which only the tests use.

The first task found out what Dependabot sees of these (`D-340`); see the findings below.

## Design

### The Dependabot entry

Add one entry for the `maven` ecosystem to `.github/dependabot.yml`, for the root POM and its modules, with a daily interval, which Dependabot runs on weekdays (`R-CI-27`), and no `target-branch`, so every pull request targets `main` and none merges by itself (`R-CI-28`).
The entry has the seven-day `cooldown` of the `github-actions` entry, so a compromised release is likely found before it is proposed, except for Quarkus patches, which `exclude` lists (`D-339`).
Dependabot's security updates take no part in the cooldown, which is how it works and not something the file sets (`R-CI-34`, `D-339`).
Dependabot opens security updates for an eligible alert through the same entry, against the default branch, so the entry needs no setting for them; a pull-request limit and labels follow the `github-actions` entry.

The `ignore` rules keep a proposal inside the constitution's lines (`R-CI-31`, `R-CI-32`, `D-338`):

- `io.quarkus.platform:*` ignores `version-update:semver-major` and `version-update:semver-minor`, so Quarkus moves only inside 3.40 (`C-2`);
- the `org.keycloak` artifacts that `keycloak.baseline.version` names ignore every update, because the baseline is the oldest supported version and changes only with the supported versions (`R-CI-31`, [new Keycloak minor](../../../docs/development/recipes/new-keycloak-minor.md));
- the Keycloak 26.8 test target stays a manual update, because Dependabot cannot see it (`D-343`).

- Jackson, Micrometer and Infinispan, which the SPI compiles against at the Keycloak baseline's versions, ignore every update (`R-CI-33`).
  Vert.x has no version of its own, because the Quarkus BOM manages `vertx-http-proxy`, so it moves with the platform.

The test libraries and the plugins get no `ignore`, so Dependabot proposes them and the maintainer chooses versions that the selected Quarkus release supports (`R-CI-33`, `D-338`).

### Keeping the supported versions in step

A pull request that changes `keycloak.latest.version` also changes the upgrade path of `docs/supported-versions.md` and `.github/supported-versions.json`; `CheckIds.java` already fails when the POM's default path differs from the JSON, so the pull request fails until the maintainer edits the JSON and runs `java .github/scripts/CheckIds.java --fix`.
No new check is needed, and no pull request merges with a path that the page does not show.
The maintainer runs the default path and the other upgrade paths on the pull request, as CI does for a change to the versions, and checks the proposal against `C-2` (`R-CI-29`).

### Findings and failures

Nothing in the workflows reads Dependabot's alerts or its pull requests' results as a gate, and the plan adds nothing that does (`R-CI-35`, `D-341`).
The first task checks that no required status check, ruleset or workflow turns a Dependabot alert or a failed Dependabot run into a failed pull request, release or snapshot, and removes one if it finds it.
A pull request of Dependabot runs the same checks as any other, so a proposal that breaks the build fails like a change that does, and blocks nothing else.

### Non-default branches

Dependabot's version updates target one branch and its security updates only the default branch, so the entry adds no `target-branch` for a maintained branch (`D-342`).
The maintainer selects what to backport from `main` when the branch needs it, as the contributor page says (`R-CI-30`).

### The contributor page

Add `docs/development/recipes/dependency-updates.md`, one page with a first sentence that names the changes that need it, as `R-DEV-13` asks:

- where Dependabot's pull requests and its update log are, under the repository's Insights, Dependency graph, Dependabot, and what a security update is;
- how to review a pull request: the rules of `R-CI-29` and `R-CI-33`, the upgrade-path check for a Keycloak change, and the `--fix` of the supported versions;
- how to handle a dependency that it cannot update, because the fix is missing or does not fit a supported Keycloak or Quarkus version (`A-95`): leave the pull request open or close it with the reason, and state a limitation in `.spec/known-limitations.md` only if users are exposed;
- that an absent pull request is no proof that the build is free of vulnerabilities (`A-94`);
- how to update the Keycloak 26.8 test target to a new patch release, which Dependabot cannot propose (`D-343`), in steps that a maintainer can hand to an agent:
  change `keycloak.latest.version` in `pom.xml`;
  set the new `green` version in the default path and the paths of `.github/supported-versions.json` that name the old patch, and run `java .github/scripts/CheckIds.java --fix`;
  update what `CheckIds.java` reports as disagreeing, such as the version defaults of `examples/compose/compose.yaml`, the image and Operator pins under `examples/kubernetes/` and `switchyard-dist/src/main/assembly/dist.env`, as step 2 of [new Keycloak minor](../../../docs/development/recipes/new-keycloak-minor.md) lists;
  run `dev/ci.sh verify upgrade-paths docs` and commit with a plain sentence such as "Keycloak 26.8.3 is the test target";
- how to backport an update to a maintained branch.

`AGENTS.md` gets one row in its table for "A Dependabot pull request", within the size check of `CheckIds.java`.

## Decisions

- **D-338** Let Dependabot propose Maven updates and keep them inside the constitution with `ignore` rules: Quarkus by patch, the Keycloak artifacts never, and the other libraries for the maintainer to choose.
  Why: a Quarkus or Keycloak minor, or a baseline change, is a decision of its own (`C-2`), while the patches carry the security fixes, and the other libraries move with the platform that the maintainer selects.
  Alternatives rejected: ignoring every Keycloak and Quarkus update, which leaves the fixes to a manual check that nobody remembers (`D-151`); allowing every update, which proposes a minor that breaks `C-2`; and `groups` that merge several libraries into one pull request, which hide which one breaks the build.
  Revisit if the first task finds that `ignore` cannot tell the baseline from the target, or when the Quarkus line changes.
  Supersedes the Maven part of `D-151`; the pinned actions stay as they are.
- **D-339** Use the cooldown of the actions entry, seven days, except for Quarkus patches, and rely on Dependabot's rule that security updates ignore it.
  Why: one rule for every ecosystem, and a vulnerability fix is not delayed (`R-CI-34`); Quarkus patches carry fixes of its third-party dependencies, which Dependabot's alerts do not see through the BOM, so they are proposed at once, and no Keycloak update is proposed (`D-343`).
  Alternatives rejected: a cooldown for Quarkus, which delays those fixes by a week, and no cooldown for any Maven dependency, which proposes a release in its first hours, and a longer cooldown, which delays patches that are not security fixes.
  Revisit if Dependabot starts to apply a cooldown to security updates, or the first task shows that it does.
- **D-343** Keep the Keycloak 26.8 test target a manual update.
  Why: Dependabot does not resolve `keycloak.latest.version`, and a dummy dependency or a scheduled workflow is more machinery than the target's few patch releases justify.
  Alternatives rejected: a test-scoped dependency that reads the property, which makes the `ignore` rules tell two uses of the same artifacts apart, and a workflow like the nightly pin update.
  Revisit if Dependabot resolves such properties or the manual updates are forgotten.
- **D-340** Settle what Dependabot sees of the POMs in the first task, with the Dependabot CLI on a copy of the repository, and stop for a plan change if it cannot follow `keycloak.latest.version`.
  Why: the chain of properties may hide the 26.8 target from it, and a configuration that never proposes it would look finished.
  Alternatives rejected: trusting the documentation of property resolution, and adding a dependency only to expose the property.
  Revisit if Dependabot's resolution of properties changes.
- **D-341** Add no gate on Dependabot's findings or failed runs.
  Why: dependency updates are housekeeping, not a quality gate, and the maintainer accepts that a finding without a compatible fix stays open (`A-95`).
  Alternatives rejected: a required check on the alerts, a scheduled scan that fails the build, and a promised review period for findings.
  Revisit if the maintainer wants a release to wait for a fix.
- **D-342** Add no automation for maintained non-default branches.
  Why: Dependabot cannot target them with security updates, and the maintainer backports what each branch needs.
  Alternatives rejected: a second entry with `target-branch`, which proposes version updates but not security updates, and a workflow that cherry-picks.
  Revisit when a branch is maintained for more than a short time.

## Requirement → verification mapping

| Requirement | Verified by |
|---|---|
| `R-CI-27` and `R-CI-28` | `dependabot.yml` is valid for GitHub (the Dependabot page shows no error) and has the entry with the daily interval, no `target-branch` and no automerge setting; the Dependabot log of the first run on `main` lists the root POM and the modules. |
| `R-CI-29` and `R-CI-33` | The contributor page states the checks; a Keycloak proposal fails `CheckIds.java` until the supported versions follow, which the first task shows on a copy with a changed `keycloak.latest.version`. |
| `R-CI-31` | The Dependabot CLI on a copy proposes no Keycloak update (T-377). |
| `R-CI-32` | The Dependabot CLI on a copy proposes a Quarkus patch in 3.40 and none for 3.41 or 4. |
| `R-CI-34` | Dependabot's documentation states that cooldown skips security updates; the first security update of the repository, or a test repository, shows it. |
| `R-CI-35` | The first task's review of the rulesets, the required checks and the workflows finds no gate on Dependabot; a Dependabot pull request that fails its build leaves the release workflow and `main` unaffected. |
| `R-CI-30` | The contributor page exists, passes `ci-docs.sh` and is linked from `AGENTS.md` and the developer guide. |
| `R-CI-18` | The `github-actions` entry is unchanged in its interval, its cooldown and its pins. |

## Documents to update

- Fold the accepted requirements and their decisions into [CI and release](../../capabilities/ci-and-release.md) in the feature's last task; `R-CI-18` there loses "Maven dependencies stay manual".
- The new page `docs/development/recipes/dependency-updates.md`, one row in `AGENTS.md` and the developer guide's list of recipes; `docs/development/keeping-docs-current.md` only if a row of its table changes.
- The release notes need no line, because the change reaches no user or operator.
- `.github/dependabot.yml`'s header comment, which says Maven updates stay manual.
- Review the threat model and the PRFAQ at the last task; the proposals change no data that users see.

## Findings of T-377

The Dependabot CLI (v1.99.0) ran on a copy of the POMs with the planned `ignore` rules.

- It proposes updates for `quarkus.platform.version`, the baseline Keycloak artifacts and the e2e provider's blue version, which is the baseline.
  It never proposes `keycloak.latest.version`, because only an `artifactItem` of a plugin reads it through the green properties and Dependabot does not resolve that.
  The 26.8 test target therefore stays a manual update (`D-343`).
- `org.keycloak:*` and `org.keycloak.testframework:*` ignored entirely leave no Keycloak proposal, which is what the baseline needs.
- `io.quarkus.platform:*` with `version-update:semver-major` and `semver-minor` ignored proposes `3.40.2` and not `4.0.2`.
  The four-part `3.40.1.2` is read as a patch step.
- Without a rule Dependabot also proposes Vert.x 5, Micrometer 1.18, Infinispan 16.3 and Jackson 2.23, which the Quarkus platform manages; the entry ignores the three that the SPI pins to the baseline, and the redundant `vertx.version` pin was removed so the BOM's version applies (`R-CI-33`).

## Findings of T-378

No workflow reads Dependabot alerts, runs or pull requests as a gate; `tool-updates.yml` only mentions Dependabot in a comment.
The ruleset `main` requires the status check `summary` and has no code-scanning or dependency-review rule, and no branch protection exists, so a finding or a failed Dependabot run blocks no pull request, release or snapshot (`R-CI-35`).
The comment in `tool-updates.yml` that says Dependabot updates only the pinned actions becomes wrong with this feature and is fixed with the entry.

## Risks

- Dependabot's coverage is incomplete (`A-94`); a quiet week is not proof that the build is free of vulnerabilities.
- A fix may not exist or may not fit a supported platform (`A-95`); the pull request then stays open and the contributor page says what to do.
- Quarkus' four-part versions, such as `3.40.1.2`, may not map to Dependabot's update types as expected; the first task checks that a fourth-part change counts as a patch.
- A proposal for a library that Quarkus manages can break the proxy at runtime although it compiles; the maintainer's review and CI are the only guards (`R-CI-33`).

When a risk becomes a problem during a task, the simpler solution wins over the complete but complex one, and the gaps of the simple solution go to the maintainer for discussion.
